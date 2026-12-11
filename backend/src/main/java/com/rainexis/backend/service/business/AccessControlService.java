package com.rainexis.backend.service.business;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 访问权限控制服务
 * 封装跨实体间的权限校验逻辑，确保用户只能操作自己有权访问的资源
 * - 教师可查看统一总任务，只能管理本人负责班级的作业、学生，不以发布人为权限依据
 * - 学生只能访问自己的提交、本班已发布的作业
 */
@Service
public class AccessControlService {
    private static final int LOOKUP_BATCH_SIZE = 500;
    private final TAssignmentMapper assignmentMapper;
    private final TSubmissionMapper submissionMapper;
    private final TUserMapper userMapper;
    private final AssignmentClassService assignmentClassService;
    private final SemesterService semesterService;
    private final TeacherClassService teacherClassService;

    public AccessControlService(TAssignmentMapper assignmentMapper,
                                TSubmissionMapper submissionMapper,
                                TUserMapper userMapper,
                                AssignmentClassService assignmentClassService,
                                SemesterService semesterService, TeacherClassService teacherClassService) {
        this.assignmentMapper = assignmentMapper;
        this.submissionMapper = submissionMapper;
        this.userMapper = userMapper;
        this.assignmentClassService = assignmentClassService;
        this.semesterService = semesterService;
        this.teacherClassService = teacherClassService;
    }

    /** 总任务和原流程作业的创建、编辑、统一发布仅允许管理员；本班开放走独立接口。 */
    public TAssignment requireAssignmentOwner(Long assignmentId) {
        AuthContext.requireAdmin();
        TAssignment assignment = assignmentMapper.selectById(assignmentId);
        if (assignment == null) {
            throw BusinessException.notFound("作业不存在");
        }
        assignmentClassService.attachClassNames(assignment);
        return assignment;
    }

    /** 校验教师可访问作业：管理员可访问全部，普通教师只能访问发布到本班的作业。 */
    public TAssignment requireAssignmentAccess(Long assignmentId) {
        AuthContext.requireTeacher();
        TAssignment assignment = assignmentMapper.selectById(assignmentId);
        if (assignment == null) {
            throw BusinessException.notFound("作业不存在");
        }
        AuthUser current = AuthContext.get();
        if (!current.isAdmin() && Boolean.TRUE.equals(assignment.getTeacherReleaseRequired()) && !"published".equals(assignment.getStatus())) {
            throw BusinessException.forbidden("总任务尚未下发");
        }
        if (!assignmentClassService.teacherCanAccess(assignment, current)) {
            throw BusinessException.forbidden("只能访问本班作业");
        }
        assignmentClassService.attachClassNames(assignment);
        return assignment;
    }

    /** 校验学生是否有权查看该作业（已发布且同班） */
    public TAssignment requireStudentCanViewAssignment(Long assignmentId) {
        AuthContext.requireStudent();
        TAssignment assignment = assignmentMapper.selectById(assignmentId);
        if (assignment == null || !"published".equals(assignment.getStatus()) || Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())) {
            throw BusinessException.notFound("作业不存在或未发布");
        }
        semesterService.requireActive(assignment.getSemesterId());
        if (assignment.getStartTime() != null && LocalDateTime.now().isBefore(assignment.getStartTime())) {
            throw BusinessException.conflict("尚未到本班作业开始时间");
        }
        if (!assignmentClassService.includesClass(assignment, AuthContext.get().className())) {
            throw BusinessException.forbidden("只能查看本班作业");
        }
        assignmentClassService.attachClassNames(assignment);
        return assignment;
    }

    /** 校验教师有权访问指定提交记录 */
    public TSubmission requireTeacherSubmissionAccess(Long submissionId) {
        AuthContext.requireTeacher();
        TSubmission submission = submissionMapper.selectById(submissionId);
        if (submission == null) {
            throw BusinessException.notFound("提交不存在");
        }
        requireAssignmentAccess(submission.getAssignmentId());
        if (!canTeacherAccessSubmission(submission)) {
            throw BusinessException.forbidden("只能访问本班学生提交");
        }
        return submission;
    }

    public boolean canTeacherAccessSubmission(Long submissionId) {
        TSubmission submission = submissionMapper.selectById(submissionId);
        return canTeacherAccessSubmission(submission);
    }

    public boolean canTeacherAccessSubmission(TSubmission submission) {
        if (submission == null) {
            return false;
        }
        AuthUser current = AuthContext.get();
        if (current.isAdmin()) {
            return true;
        }
        TAssignment assignment = assignmentMapper.selectById(submission.getAssignmentId());
        if (assignment == null || !assignmentClassService.teacherCanAccess(assignment, current)) {
            return false;
        }
        TUser student = userMapper.selectById(submission.getStudentId());
        return student != null && teacherClassService.manages(current, student.getClassName());
    }

    /** 校验学生只能访问自己的提交记录 */
    public TSubmission requireStudentOwnSubmission(Long submissionId) {
        AuthContext.requireStudent();
        TSubmission submission = submissionMapper.selectById(submissionId);
        if (submission == null || !AuthContext.get().id().equals(submission.getStudentId())) {
            throw BusinessException.forbidden("只能访问自己的提交");
        }
        return submission;
    }

    /** 校验教师有权管理指定学生（必须是教师本班的学生） */
    public TUser requireTeacherCanManageStudent(Long studentId) {
        AuthContext.requireTeacher();
        TUser student = userMapper.selectById(studentId);
        if (student == null || !"student".equals(student.getRole())) {
            throw BusinessException.notFound("学生不存在");
        }
        AuthUser current = AuthContext.get();
        if (!current.isAdmin() && !teacherClassService.manages(current, student.getClassName())) {
            throw BusinessException.forbidden("只能管理自己班级的学生");
        }
        return student;
    }

    public boolean canReadAssignmentStats(AuthUser current, TAssignment assignment) {
        return assignment != null
                && assignmentClassService.teacherCanAccess(assignment, current);
    }

    /** 统计沿用作业和学生班级的双重权限，批量加载必要字段。 */
    public Map<Long, TAssignment> readableTokenSubmissions(AuthUser current, Set<Long> submissionIds) {
        List<TSubmission> submissions = lookup(submissionIds, ids -> submissionMapper.selectList(
                new LambdaQueryWrapper<TSubmission>().select(TSubmission::getId, TSubmission::getAssignmentId,
                        TSubmission::getStudentId).in(TSubmission::getId, ids)));
        Set<Long> assignmentIds = new HashSet<>();
        Set<Long> studentIds = new HashSet<>();
        for (TSubmission submission : submissions) {
            if (submission.getAssignmentId() != null) assignmentIds.add(submission.getAssignmentId());
            if (submission.getStudentId() != null) studentIds.add(submission.getStudentId());
        }

        Set<String> managedClasses = current.isAdmin() ? Set.of() : new HashSet<>(teacherClassService.managedClasses(current));
        Map<Long, TAssignment> assignments = new HashMap<>();
        lookup(assignmentIds, ids -> {
            List<TAssignment> batch = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>()
                    .select(TAssignment::getId, TAssignment::getTitle, TAssignment::getClassName,
                            TAssignment::getStatus, TAssignment::getTeacherReleaseRequired)
                    .in(TAssignment::getId, ids));
            if (current.isAdmin()) return batch;
            Set<Long> visible = assignmentClassService.visibleAssignmentIds(batch, managedClasses);
            return batch.stream().filter(item -> visible.contains(item.getId())).toList();
        }).forEach(assignment -> assignments.put(assignment.getId(), assignment));

        Set<Long> managedStudents = new HashSet<>();
        if (!current.isAdmin()) {
            lookup(studentIds, ids -> userMapper.selectList(new LambdaQueryWrapper<TUser>()
                    .select(TUser::getId, TUser::getClassName).in(TUser::getId, ids)))
                    .stream().filter(student -> managedClasses.contains(student.getClassName()))
                    .forEach(student -> managedStudents.add(student.getId()));
        }
        Map<Long, TAssignment> visible = new HashMap<>();
        for (TSubmission submission : submissions) {
            TAssignment assignment = assignments.get(submission.getAssignmentId());
            if (assignment != null && (current.isAdmin() || managedStudents.contains(submission.getStudentId()))) {
                visible.put(submission.getId(), assignment);
            }
        }
        return visible;
    }

    private <T> List<T> lookup(Collection<Long> keys, Function<List<Long>, List<T>> query) {
        List<Long> ids = new ArrayList<>(keys);
        List<T> results = new ArrayList<>();
        for (int offset = 0; offset < ids.size(); offset += LOOKUP_BATCH_SIZE) {
            results.addAll(query.apply(ids.subList(offset, Math.min(offset + LOOKUP_BATCH_SIZE, ids.size()))));
        }
        return results;
    }

    public boolean sameClass(String expected, String actual) {
        return expected != null && !expected.isBlank() && expected.equals(actual);
    }
}
