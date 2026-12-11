package com.rainexis.backend.service.business;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TAssignmentClass;
import com.rainexis.backend.mapper.TAssignmentClassMapper;
import com.rainexis.backend.security.AuthUser;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class AssignmentClassService {
    private final TAssignmentClassMapper assignmentClassMapper;
    private final TeacherClassService teacherClassService;

    public AssignmentClassService(TAssignmentClassMapper assignmentClassMapper, TeacherClassService teacherClassService) {
        this.assignmentClassMapper = assignmentClassMapper;
        this.teacherClassService = teacherClassService;
    }

    public List<String> normalize(List<String> classNames) {
        if (classNames == null) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String className : classNames) {
            if (className == null || className.isBlank()) {
                continue;
            }
            for (String part : className.split("[,，]")) {
                if (!part.isBlank()) {
                    unique.add(part.trim());
                }
            }
        }
        return List.copyOf(unique);
    }

    public void replaceClasses(Long assignmentId, List<String> classNames) {
        assignmentClassMapper.delete(new LambdaQueryWrapper<TAssignmentClass>()
                .eq(TAssignmentClass::getAssignmentId, assignmentId));
        for (String className : normalize(classNames)) {
            TAssignmentClass row = new TAssignmentClass();
            row.setAssignmentId(assignmentId);
            row.setClassName(className);
            row.setCreatedAt(LocalDateTime.now());
            assignmentClassMapper.insert(row);
        }
    }

    public List<String> classNames(TAssignment assignment) {
        if (assignment == null || assignment.getId() == null) {
            return List.of();
        }
        List<String> linkedClasses = assignmentClassMapper.selectList(new LambdaQueryWrapper<TAssignmentClass>()
                        .eq(TAssignmentClass::getAssignmentId, assignment.getId())
                        .orderByAsc(TAssignmentClass::getId))
                .stream()
                .map(TAssignmentClass::getClassName)
                .filter(value -> value != null && !value.isBlank())
                .toList();
        if (!linkedClasses.isEmpty()) {
            return normalize(linkedClasses);
        }
        return parseLegacyClassName(assignment.getClassName());
    }

    public TAssignment attachClassNames(TAssignment assignment) {
        if (assignment != null) {
            assignment.setClassNames(classNames(assignment));
        }
        return assignment;
    }

    public List<TAssignment> attachClassNames(List<TAssignment> assignments) {
        assignments.forEach(this::attachClassNames);
        return assignments;
    }

    public List<Long> assignmentIdsForClass(String className) {
        if (className == null || className.isBlank()) {
            return List.of();
        }
        return assignmentClassMapper.selectList(new LambdaQueryWrapper<TAssignmentClass>()
                        .eq(TAssignmentClass::getClassName, className.trim()))
                .stream()
                .map(TAssignmentClass::getAssignmentId)
                .distinct()
                .toList();
    }

    public boolean includesClass(TAssignment assignment, String className) {
        if (assignment == null) {
            return false;
        }
        List<String> classes = classNames(assignment);
        if (classes.isEmpty()) {
            return className == null || className.isBlank();
        }
        return className != null && classes.contains(className);
    }

    public List<String> visibleClassNames(TAssignment assignment, AuthUser current) {
        if (Boolean.TRUE.equals(assignment.getTeacherReleaseRequired()) && !current.isAdmin()) {
            return managedClassNames(current);
        }
        List<String> classes = classNames(assignment);
        if ("admin".equals(current.role())) {
            return classes;
        }
        return managedClassNames(current).stream().filter(classes::contains).toList();
    }

    public List<String> managedClassNames(AuthUser current) {
        return teacherClassService.managedClasses(current);
    }

    /** 管理员的全局查看权限，不等于以任课老师身份发布所有班级。 */
    public List<String> ownClassNames(TAssignment assignment, AuthUser current) {
        if (Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())) return managedClassNames(current);
        List<String> targets = classNames(assignment);
        return managedClassNames(current).stream().filter(targets::contains).toList();
    }

    public boolean teacherCanAccess(TAssignment assignment, AuthUser current) {
        if (current.isAdmin()) return true;
        if (Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())) return "published".equals(assignment.getStatus());
        // teacherId 记录发布人；班级管理权限以当前负责班级为准，管理员代发不改变归属。
        return sharesClass(classNames(assignment), managedClassNames(current));
    }

    Set<Long> visibleAssignmentIds(List<TAssignment> assignments, Set<String> managedClasses) {
        if (assignments.isEmpty()) return Set.of();
        List<Long> ids = assignments.stream().map(TAssignment::getId).toList();
        Map<Long, List<String>> linked = new HashMap<>();
        assignmentClassMapper.selectList(new LambdaQueryWrapper<TAssignmentClass>()
                        .select(TAssignmentClass::getAssignmentId, TAssignmentClass::getClassName)
                        .in(TAssignmentClass::getAssignmentId, ids))
                .stream().filter(row -> row.getClassName() != null && !row.getClassName().isBlank())
                .forEach(row -> linked.computeIfAbsent(row.getAssignmentId(), ignored -> new ArrayList<>())
                        .add(row.getClassName()));
        Set<Long> visible = new LinkedHashSet<>();
        for (TAssignment assignment : assignments) {
            boolean permitted = Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())
                    ? "published".equals(assignment.getStatus())
                    : sharesClass(linked.containsKey(assignment.getId())
                                    ? normalize(linked.get(assignment.getId())) : parseLegacyClassName(assignment.getClassName()),
                            managedClasses);
            if (permitted) visible.add(assignment.getId());
        }
        return visible;
    }

    private boolean sharesClass(List<String> targets, java.util.Collection<String> managedClasses) {
        return targets.stream().anyMatch(managedClasses::contains);
    }

    public List<String> allManagedClassNames() {
        return teacherClassService.allManagedClasses();
    }

    public List<String> parseLegacyClassName(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                result.add(part.trim());
            }
        }
        return normalize(result);
    }
}
