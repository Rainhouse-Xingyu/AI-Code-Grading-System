package com.rainexis.backend.service.business;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * M03 升级后的后台任务派发与恢复调度器：
 * - 队列模式：施加 maxQueuedTasks 背压上限，仅以原子 dispatch_status='dispatching' 领取并推入 Redis Stream（不误标 running）；
 * - 同步模式：以 maxConcurrentTasks 限制并发执行线程；
 * - 超时恢复：委托 AiScoringService.recoverStaleTasks() 分类处理派发中断、租约失效、回调补偿超时，绝不误回收排队中或健康心跳中的任务。
 */
@Service
public class AiTaskDispatcherService {
    private final TAiTaskMapper taskMapper;
    private final TSubmissionMapper submissionMapper;
    private final AiScoringService aiScoringService;
    private final ExecutorService executor;
    private final AtomicInteger activeTasks = new AtomicInteger(0);
    private final boolean dispatcherEnabled;
    private final int maxConcurrentTasks;
    private final int runningTimeoutMinutes;
    private final RuntimeConfigService runtimeConfigService;

    public AiTaskDispatcherService(TAiTaskMapper taskMapper,
                                   TSubmissionMapper submissionMapper,
                                   AiScoringService aiScoringService,
                                   @Value("${app.ai.dispatcher-enabled}") boolean dispatcherEnabled,
                                   @Value("${app.ai.max-concurrent-tasks}") int maxConcurrentTasks,
                                   @Value("${app.ai.running-timeout-minutes}") int runningTimeoutMinutes,
                                   RuntimeConfigService runtimeConfigService) {
        this.taskMapper = taskMapper;
        this.submissionMapper = submissionMapper;
        this.aiScoringService = aiScoringService;
        this.dispatcherEnabled = dispatcherEnabled;
        this.maxConcurrentTasks = Math.max(1, maxConcurrentTasks);
        this.runningTimeoutMinutes = Math.max(5, runningTimeoutMinutes);
        this.runtimeConfigService = runtimeConfigService;
        this.executor = Executors.newFixedThreadPool(this.maxConcurrentTasks);
    }

    @Scheduled(fixedDelayString = "${app.ai.dispatch-interval-ms}")
    public void dispatchPendingTasks() {
        if (!dispatcherEnabled()) {
            return;
        }
        aiScoringService.recoverStaleTasks();
        int threadSlots = maxConcurrentTasks() - activeTasks.get();
        if (threadSlots <= 0) {
            return;
        }
        int slots = threadSlots;
        boolean queueMode = aiScoringService.isQueueEnabled();
        if (queueMode) {
            Long inFlight = taskMapper.selectCount(new LambdaQueryWrapper<TAiTask>()
                    .in(TAiTask::getStatus, List.of(AiScoringService.TASK_QUEUED, AiScoringService.TASK_RUNNING, AiScoringService.TASK_CALLBACK_PENDING)));
            int queueSlots = Math.max(0, aiScoringService.maxQueuedTasks() - (inFlight == null ? 0 : inFlight.intValue()));
            slots = Math.min(threadSlots, queueSlots);
            if (slots <= 0) {
                return;
            }
        }
        List<TAiTask> pending = taskMapper.selectList(new LambdaQueryWrapper<TAiTask>()
                .eq(TAiTask::getStatus, AiScoringService.TASK_PENDING)
                .and(w -> w.isNull(TAiTask::getDispatchStatus)
                        .or().in(TAiTask::getDispatchStatus, List.of("not_dispatched", "dispatch_failed")))
                .orderByAsc(TAiTask::getCreatedAt)
                .last("limit " + slots));
        for (TAiTask task : pending) {
            if (!aiScoringService.canSafelyDispatchTask(task)) {
                continue;
            }
            if (!claim(task, queueMode)) {
                continue;
            }
            activeTasks.incrementAndGet();
            executor.submit(() -> {
                try {
                    aiScoringService.logTask(task, "INFO", queueMode ? "后台调度器已领取任务，准备写入可靠队列" : "后台调度器已领取任务，进入模型评分", 0);
                    aiScoringService.processTask(task.getId());
                } catch (Exception ignored) {
                    // processTask 已负责写失败/补偿状态和错误日志，这里只保证并发计数释放。
                } finally {
                    activeTasks.decrementAndGet();
                }
            });
        }
    }

    public int activeTasks() {
        return activeTasks.get();
    }

    public int maxConcurrentTasks() {
        return Math.min(maxConcurrentTasks, Math.max(1, runtimeConfigService.getInt("AI_MAX_CONCURRENT_TASKS", maxConcurrentTasks)));
    }

    public int maxQueuedTasks() {
        return aiScoringService.maxQueuedTasks();
    }

    private boolean claim(TAiTask task, boolean queueMode) {
        LocalDateTime now = LocalDateTime.now();
        int updated;
        if (queueMode) {
            // 队列模式：原子置 dispatch_status='dispatching'，任务保持 status='pending'、start_time=NULL，绝不误标 running
            updated = taskMapper.update(null, new LambdaUpdateWrapper<TAiTask>()
                    .eq(TAiTask::getId, task.getId())
                    .eq(TAiTask::getStatus, AiScoringService.TASK_PENDING)
                    .and(w -> w.isNull(TAiTask::getDispatchStatus)
                            .or().in(TAiTask::getDispatchStatus, List.of("not_dispatched", "dispatch_failed")))
                    .set(TAiTask::getDispatchStatus, "dispatching")
                    .set(TAiTask::getDispatchStartedAt, now));
        } else {
            updated = taskMapper.update(null, new LambdaUpdateWrapper<TAiTask>()
                    .eq(TAiTask::getId, task.getId())
                    .eq(TAiTask::getStatus, AiScoringService.TASK_PENDING)
                    .set(TAiTask::getStatus, AiScoringService.TASK_RUNNING)
                    .set(TAiTask::getDispatchStatus, "not_required")
                    .set(TAiTask::getStartTime, now)
                    .set(TAiTask::getHeartbeatAt, now)
                    .set(TAiTask::getLeaseExpiresAt, now.plusSeconds(aiScoringService.leaseTtlSeconds())));
        }
        if (updated <= 0) {
            return false;
        }
        TSubmission submission = submissionMapper.selectById(task.getSubmissionId());
        if (submission != null && !"scoring".equals(submission.getStatus()) && !"published".equals(submission.getStatus())) {
            submission.setStatus("scoring");
            submissionMapper.updateById(submission);
        }
        if (!queueMode) {
            task.setStatus(AiScoringService.TASK_RUNNING);
            task.setStartTime(now);
        } else {
            task.setDispatchStatus("dispatching");
            task.setDispatchStartedAt(now);
        }
        return true;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private boolean dispatcherEnabled() {
        return runtimeConfigService.getBoolean("AI_DISPATCHER_ENABLED", dispatcherEnabled);
    }

    @SuppressWarnings("unused")
    private int runningTimeoutMinutes() {
        return Math.max(5, runtimeConfigService.getInt("AI_RUNNING_TIMEOUT_MINUTES", runningTimeoutMinutes));
    }
}
