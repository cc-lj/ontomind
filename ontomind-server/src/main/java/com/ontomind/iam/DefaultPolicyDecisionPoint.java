package com.ontomind.iam;

import com.ontomind.iam.model.IamGroup;
import com.ontomind.iam.model.IamGroupMember;
import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRole;
import com.ontomind.iam.model.IamRoleAssignment;
import com.ontomind.iam.model.IamRolePolicy;
import com.ontomind.iam.repository.IamGroupMemberRepository;
import com.ontomind.iam.repository.IamGroupRepository;
import com.ontomind.iam.repository.IamPolicyRepository;
import com.ontomind.iam.repository.IamRoleAssignmentRepository;
import com.ontomind.iam.repository.IamRolePolicyRepository;
import com.ontomind.iam.repository.IamRoleRepository;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.repository.DataSourceRepository;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.repository.TenantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 默认 PDP：deny-by-default + 显式 deny 优先 + 双向向下继承。
 * <ul>
 *   <li>主体投影：用户 → 组(可嵌套) → 组织；服务主体 → 自身（SERVICE 赋值）。</li>
 *   <li>资源投影：instance → tenant → organization。</li>
 *   <li>行/列级：返回被禁谓词 deny-list（P3，含 SpEL 条件求值）。</li>
 *   <li>缓存：主体有效赋值 / 角色动作 走 {@link GrantCache}（TTL + 失效），批量查询消除 N+1。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class DefaultPolicyDecisionPoint implements PolicyDecisionPoint {

    private final IamRoleAssignmentRepository assignmentRepository;
    private final IamGroupMemberRepository groupMemberRepository;
    private final IamGroupRepository groupRepository;
    private final IamRolePolicyRepository rolePolicyRepository;
    private final IamPolicyRepository policyRepository;
    private final IamRoleRepository roleRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final TenantRepository tenantRepository;
    private final DataSourceRepository dataSourceRepository;
    private final GrantCache cache;
    private final ConditionEvaluator conditionEvaluator;

    /** 内置角色 fallback（V146 落库前 / 未知角色的兜底）。 */
    private static final Map<String, Set<Action>> BUILTIN_ROLE_ACTIONS = Map.of(
            "role-org-admin",       EnumSet.of(Action.READ, Action.WRITE, Action.DELETE),
            "role-tenant-admin",    EnumSet.of(Action.READ, Action.WRITE, Action.DELETE),
            "role-instance-writer", EnumSet.of(Action.READ, Action.WRITE),
            "role-instance-reader", EnumSet.of(Action.READ)
    );

    private record SubjectRef(String type, String id) {
    }

    @Override
    public Decision decide(Subject subject, Action action, Resource resource) {
        // 平台超管（tm_user.role=ADMIN）跨组织全权限，直接放行，不受组织作用域/数据策略钳制。
        // 与 Spring Security hasRole('ADMIN') 口径对齐：根账号不应被细粒度 IAM 锁死在 default-org。
        if (subject != null && subject.platformAdmin()) {
            return Decision.allowDecision();
        }
        if (subject == null || subject.anonymous()) {
            return Decision.deny("未认证");
        }
        List<Resource> resourceAncestors = resolveResourceAncestors(resource);
        List<IamRoleAssignment> assignments = subject.servicePrincipal()
                ? assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_SERVICE, subject.id())
                : collectAssignments(subject);
        return decide(assignments, subject, action, resourceAncestors);
    }

    private Decision decide(List<IamRoleAssignment> assignments, Subject subject, Action action,
                            List<Resource> resourceAncestors) {
        // 显式 deny 优先
        for (IamRoleAssignment a : assignments) {
            if (IamRoleAssignment.EFFECT_DENY.equals(a.getEffect()) && matches(a, resourceAncestors)) {
                return Decision.deny("被显式拒绝");
            }
        }
        Resource resource = resourceAncestors.get(0);
        // allow 判定
        boolean allowed = false;
        for (IamRoleAssignment a : assignments) {
            if (IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect())
                    && matches(a, resourceAncestors)
                    && roleGrantsAction(a.getRoleId(), action)) {
                // 数据策略「实例库」scope 作 allow-list（方案1）：角色限定可访问的实例库，只读路径下非该实例则跳过该授权
                if (Action.READ.equals(action)
                        && IamRoleAssignment.SCOPE_INSTANCE.equals(resource.scopeType())
                        && !roleAllowsInstance(a.getRoleId(), resource.scopeId())) {
                    continue;
                }
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            return Decision.deny("无授权");
        }
        Restrictions restrictions = computeRestrictions(assignments, subject, action, resourceAncestors);
        return Decision.allowDecision(restrictions.deniedPredicates(), restrictions.deniedClasses(),
                restrictions.allowedPredicates(), restrictions.allowedClasses());
    }

    /** 主体向上投影：user → 组(递归 parent) → 组织。 */
    private List<SubjectRef> resolveSubjectAncestors(Subject subject) {
        List<SubjectRef> refs = new ArrayList<>();
        refs.add(new SubjectRef(IamRoleAssignment.SUBJECT_USER, subject.id()));

        Set<String> allGroups = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        for (IamGroupMember m : groupMemberRepository.findByUserId(subject.id())) {
            if (allGroups.add(m.getGroupId())) {
                queue.add(m.getGroupId());
            }
        }
        while (!queue.isEmpty()) {
            String gid = queue.poll();
            groupRepository.findById(gid).ifPresent(g -> {
                if (g.getParentId() != null && allGroups.add(g.getParentId())) {
                    queue.add(g.getParentId());
                }
            });
        }

        Set<String> orgIds = new HashSet<>();
        if (!allGroups.isEmpty()) {
            for (IamGroup g : groupRepository.findAllById(allGroups)) {
                if (g.getOrganizationId() != null && !g.getOrganizationId().isBlank()) {
                    orgIds.add(g.getOrganizationId());
                }
            }
        }

        for (String gid : allGroups) {
            refs.add(new SubjectRef(IamRoleAssignment.SUBJECT_GROUP, gid));
        }
        for (String oid : orgIds) {
            refs.add(new SubjectRef(IamRoleAssignment.SUBJECT_ORGANIZATION, oid));
        }
        return refs;
    }

    /** 主体有效赋值（缓存 + 按类型批量查询）。 */
    private List<IamRoleAssignment> collectAssignments(Subject subject) {
        return cache.getSubjectAssignments(subject.id(), () -> {
            List<SubjectRef> refs = resolveSubjectAncestors(subject);
            List<IamRoleAssignment> assignments = new ArrayList<>();
            for (String type : List.of(IamRoleAssignment.SUBJECT_USER,
                    IamRoleAssignment.SUBJECT_GROUP, IamRoleAssignment.SUBJECT_ORGANIZATION)) {
                List<String> ids = refs.stream().filter(r -> r.type().equals(type)).map(SubjectRef::id).toList();
                if (!ids.isEmpty()) {
                    assignments.addAll(assignmentRepository.findBySubjectTypeAndSubjectIdIn(type, ids));
                }
            }
            return assignments;
        });
    }

    /** 资源向上投影：instance → tenant → organization（图/租户归属走缓存）。 */
    private List<Resource> resolveResourceAncestors(Resource resource) {
        List<Resource> chain = new ArrayList<>();
        chain.add(resource);
        if (IamRoleAssignment.SCOPE_INSTANCE.equals(resource.scopeType())) {
            String tenantId = cache.getGraphTenant(resource.scopeId(),
                    () -> instanceRepository.findByGraphUri(resource.scopeId())
                            .map(OntologyInstance::getTenantId).orElse(""));
            if (tenantId != null && !tenantId.isEmpty()) {
                chain.add(Resource.tenant(tenantId));
                appendOrganization(chain, tenantId);
            }
        } else if (IamRoleAssignment.SCOPE_TENANT.equals(resource.scopeType())) {
            appendOrganization(chain, resource.scopeId());
        } else if (IamRoleAssignment.SCOPE_DATASOURCE.equals(resource.scopeType())) {
            // 数据源 → 租户 → 组织（与实例同构，走缓存）
            String tenantId = cache.getDatasourceTenant(resource.scopeId(),
                    () -> dataSourceRepository.findById(resource.scopeId())
                            .map(DataSource::getTenantId).orElse(""));
            if (tenantId != null && !tenantId.isEmpty()) {
                chain.add(Resource.tenant(tenantId));
                appendOrganization(chain, tenantId);
            }
        }
        return chain;
    }

    private void appendOrganization(List<Resource> chain, String tenantId) {
        String orgId = cache.getTenantOrg(tenantId,
                () -> tenantRepository.findById(tenantId).map(t -> t.getOrganizationId()).orElse(""));
        if (orgId != null && !orgId.isBlank()) {
            chain.add(Resource.organization(orgId));
        }
    }

    /** 谓词级 + 类级限制：DENY 策略→拒绝名单，ALLOW 策略→允许名单（角色策略走缓存），含 SpEL 条件求值。 */
    private Restrictions computeRestrictions(List<IamRoleAssignment> assignments, Subject subject, Action action,
                                             List<Resource> resourceAncestors) {
        // applicableRoleIds：allow 赋值命中资源的角色（DENY/ALLOW 策略仅在其授权作用域内生效，跨租户/跨实例不越界）。
        // grantingRoleIds：applicable 且角色授予该动作的「有效授予角色」，用于 ALLOW 白名单 any-grant 判定。
        Set<String> applicableRoleIds = new HashSet<>();
        Set<String> grantingRoleIds = new HashSet<>();
        for (IamRoleAssignment a : assignments) {
            if (!IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect()) || !matches(a, resourceAncestors)) {
                continue;
            }
            applicableRoleIds.add(a.getRoleId());
            if (roleGrantsAction(a.getRoleId(), action)) {
                grantingRoleIds.add(a.getRoleId());
            }
        }

        Set<String> deniedPredicates = new HashSet<>();
        Set<String> deniedClasses = new HashSet<>();
        Set<String> allowedPredicates = new HashSet<>();
        Set<String> allowedClasses = new HashSet<>();

        // DENY：显式拒绝单调，从作用域命中的角色收集拒绝名单（deny 只在其授权的资源范围内生效）。
        for (String roleId : applicableRoleIds) {
            for (IamPolicy p : cache.getRolePolicies(roleId, () -> loadRolePolicies(roleId))) {
                if (matchesAction(p.getAction(), action)
                        && scopeMatches(p, resourceAncestors)
                        && conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    // 一个策略可含多个谓词 IRI（逗号分隔），逐个加入谓词 deny-list；复合键「graphUri\u0001IRI」剥离为裸 IRI。
                    // 谓词级「*」保留：applyPredicateFilter 按 endsWith("*") 走 STRSTARTS 通配，天然表达「全部隐藏」。
                    for (String pattern : p.getResourcePattern().split(",")) {
                        String trimmed = stripCompositeIri(pattern.trim());
                        if (!trimmed.isEmpty()) {
                            deniedPredicates.add(trimmed);
                        }
                    }
                    // 类级 deny：class_pattern（逗号分隔）逐个加入类 deny-list。
                    // 「*」（含 graphUri\u0001\u0001* 折叠标记）保留：addDeniedClassFilter 识别到「*」时注入
                    // NOT EXISTS { ?s rdf:type ?t }（不加 IN）隐藏所有有类型实例，避免 <*> 被当裸 IRI 塞进 ?t IN (...)。
                    if (p.getClassPattern() != null) {
                        for (String pattern : p.getClassPattern().split(",")) {
                            String trimmed = stripCompositeIri(pattern.trim());
                            if (!trimmed.isEmpty()) {
                                deniedClasses.add(trimmed);
                            }
                        }
                    }
                }
            }
        }

        // ALLOW：any-grant 语义——存在「有效授予且该维度无命中白名单」的角色时，该维度不受限（不钳制）；
        // 仅当所有有效授予角色都被白名单收窄时，才取各角色白名单并集注入 FILTER。
        // 修复：白名单按角色求并集，任一无白名单角色即放行，避免一个角色的白名单钳制另一角色的完整读授权。
        boolean unrestrictedPredicate = false;
        boolean unrestrictedClass = false;
        for (String roleId : grantingRoleIds) {
            boolean restrictsPredicate = false;
            boolean restrictsClass = false;
            for (IamPolicy p : cache.getRoleAllowPolicies(roleId, () -> loadAllowPolicies(roleId))) {
                if (!matchesAction(p.getAction(), action)
                        || !scopeMatches(p, resourceAncestors)
                        || !conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    continue;
                }
                // ALLOW 白名单下「*」（含 graphUri\u0001\u0001* 折叠标记）表示「全部允许」= 该维度不限制，跳过；
                // 若当普通 IRI 塞进 ?p IN (<*>) 会生成非法 SPARQL。
                for (String pattern : p.getResourcePattern().split(",")) {
                    String trimmed = stripCompositeIri(pattern.trim());
                    if (!trimmed.isEmpty() && !"*".equals(trimmed)) {
                        restrictsPredicate = true;
                        allowedPredicates.add(trimmed);
                    }
                }
                if (p.getClassPattern() != null) {
                    for (String pattern : p.getClassPattern().split(",")) {
                        String trimmed = stripCompositeIri(pattern.trim());
                        if (!trimmed.isEmpty() && !"*".equals(trimmed)) {
                            restrictsClass = true;
                            allowedClasses.add(trimmed);
                        }
                    }
                }
            }
            if (!restrictsPredicate) {
                unrestrictedPredicate = true;
            }
            if (!restrictsClass) {
                unrestrictedClass = true;
            }
        }
        if (unrestrictedPredicate) {
            allowedPredicates = Set.of();
        }
        if (unrestrictedClass) {
            allowedClasses = Set.of();
        }
        return new Restrictions(deniedPredicates, deniedClasses, allowedPredicates, allowedClasses);
    }

    /** 谓词/类限制结果（拒绝名单 + 允许名单）。 */
    private record Restrictions(Set<String> deniedPredicates, Set<String> deniedClasses,
                                Set<String> allowedPredicates, Set<String> allowedClasses) {
    }

    /** 加载某角色的 DENY PREDICATE 策略（缓存 miss 时执行，批量查询 + 预过滤）。 */
    private List<IamPolicy> loadRolePolicies(String roleId) {
        return loadRolePoliciesByEffect(roleId, IamRoleAssignment.EFFECT_DENY);
    }

    /** 加载某角色的 ALLOW PREDICATE 策略（缓存 miss 时执行，批量查询 + 预过滤）。 */
    private List<IamPolicy> loadAllowPolicies(String roleId) {
        return loadRolePoliciesByEffect(roleId, IamRoleAssignment.EFFECT_ALLOW);
    }

    private List<IamPolicy> loadRolePoliciesByEffect(String roleId, String effect) {
        Set<String> policyIds = new HashSet<>();
        for (IamRolePolicy rp : rolePolicyRepository.findByRoleId(roleId)) {
            policyIds.add(rp.getPolicyId());
        }
        if (policyIds.isEmpty()) {
            return List.of();
        }
        List<IamPolicy> result = new ArrayList<>();
        for (IamPolicy p : policyRepository.findAllById(policyIds)) {
            if (IamPolicy.RESOURCE_PREDICATE.equals(p.getResourceType())
                    && effect.equals(p.getEffect())) {
                result.add(p);
            }
        }
        return result;
    }

    private boolean scopeMatches(IamPolicy p, List<Resource> ancestors) {
        for (Resource r : ancestors) {
            if (!p.getScopeType().equals(r.scopeType())) {
                continue;
            }
            // 作用域支持多选：scope_id 用逗号合并多个实例库；'*' 表示全部实例库
            for (String sid : p.getScopeId().split(",")) {
                String s = sid.trim();
                if ("*".equals(s) || s.equals(r.scopeId())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 角色数据策略「实例库」scope 作 allow-list（方案1）：角色限定可访问的实例库。
     * <p>只看 INSTANCE 作用域的 DENY PREDICATE 策略：无实例级策略或含 {@code *} → 不限（null）；
     * 否则返回所有实例级 DENY 策略 scope_id 的并集（可访问实例集合）。</p>
     * <p>ALLOW 策略不参与实例范围收窄：ALLOW 只做谓词白名单（收窄「看哪些属性」），
     * 不应顺带把可读实例范围限制到其 scope——「在实例 A 上做谓词白名单」不改变能否访问其它实例。</p>
     */
    private Set<String> roleInstanceScope(String roleId) {
        boolean hasInstanceScoped = false;
        Set<String> allowed = new HashSet<>();
        for (IamPolicy p : cache.getRolePolicies(roleId, () -> loadRolePolicies(roleId))) {
            if (!IamRoleAssignment.SCOPE_INSTANCE.equals(p.getScopeType())) {
                continue;
            }
            hasInstanceScoped = true;
            for (String sid : p.getScopeId().split(",")) {
                String s = sid.trim();
                if ("*".equals(s)) {
                    return null; // 全实例库
                }
                allowed.add(s);
            }
        }
        return hasInstanceScoped ? allowed : null;
    }

    /** 单个角色是否可读某实例（方案1：数据策略实例库 allow-list）。 */
    private boolean roleAllowsInstance(String roleId, String graphUri) {
        Set<String> scope = roleInstanceScope(roleId);
        return scope == null || scope.contains(graphUri);
    }

    private boolean matches(IamRoleAssignment a, List<Resource> ancestors) {
        for (Resource r : ancestors) {
            if (a.getScopeType().equals(r.scopeType()) && a.getScopeId().equals(r.scopeId())) {
                return true;
            }
        }
        return false;
    }

    /** 策略动作匹配：空/blank 匹配任意（原 null 语义），否则按逗号拆分精确匹配。 */
    private boolean matchesAction(String policyAction, Action action) {
        if (policyAction == null || policyAction.isBlank()) {
            return true;
        }
        for (String a : policyAction.split(",")) {
            if (a.trim().equalsIgnoreCase(action.name())) {
                return true;
            }
        }
        return false;
    }

    /** 复合键「graphUri\u0001[type\u0001]IRI」→ 裸 IRI（取最后一个分隔符之后；兼容裸 IRI 与 2/3 段复合键）。 */
    private static String stripCompositeIri(String s) {
        int idx = s.lastIndexOf('\u0001');
        return idx >= 0 ? s.substring(idx + 1) : s;
    }

    @Override
    public String resolveGraphTenant(String graphUri) {
        return cache.getGraphTenant(graphUri,
                () -> instanceRepository.findByGraphUri(graphUri)
                        .map(OntologyInstance::getTenantId).orElse(""));
    }

    @Override
    public Set<String> resolveAllTenantGraphs(String tenantId) {
        return cache.getTenantInstances(tenantId,
                () -> instanceRepository.findByTenantId(tenantId).stream()
                        .map(OntologyInstance::getGraphUri)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Override
    public Set<String> resolveReadableGraphs(Subject subject, String tenantId) {
        if (subject != null && subject.platformAdmin()) {
            return null; // 平台超管：租户级/组织级全量授权，无需图限制
        }
        if (subject == null || subject.anonymous()) {
            return Set.of();
        }
        List<IamRoleAssignment> assignments = subject.servicePrincipal()
                ? assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_SERVICE, subject.id())
                : collectAssignments(subject);

        String orgId = cache.getTenantOrg(tenantId,
                () -> tenantRepository.findById(tenantId).map(t -> t.getOrganizationId()).orElse(""));
        if (orgId != null && orgId.isEmpty()) {
            orgId = null;
        }

        // 方案1：角色数据策略「实例库」scope 作 allow-list。
        // 租户/组织级 READ 且角色无实例级数据策略（或含 *）→ 全量（null）；
        // 否则可读实例 = 各授权角色实例级 scope 的并集（再与租户实例取交集）。
        Set<String> restricted = new HashSet<>();
        boolean unrestricted = false;
        for (IamRoleAssignment a : assignments) {
            if (!IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect())
                    || !roleGrantsAction(a.getRoleId(), Action.READ)) {
                continue;
            }
            if (IamRoleAssignment.SCOPE_INSTANCE.equals(a.getScopeType())) {
                restricted.add(a.getScopeId());
                continue;
            }
            boolean tenantHit = IamRoleAssignment.SCOPE_TENANT.equals(a.getScopeType())
                    && tenantId.equals(a.getScopeId());
            boolean orgHit = IamRoleAssignment.SCOPE_ORGANIZATION.equals(a.getScopeType())
                    && orgId != null && orgId.equals(a.getScopeId());
            if (!tenantHit && !orgHit) {
                continue;
            }
            Set<String> scope = roleInstanceScope(a.getRoleId());
            if (scope == null) {
                unrestricted = true;
            } else {
                restricted.addAll(scope);
            }
        }

        if (unrestricted) {
            return null;
        }
        if (restricted.isEmpty()) {
            return Set.of();
        }
        Set<String> tenantInstances = cache.getTenantInstances(tenantId,
                () -> instanceRepository.findByTenantId(tenantId).stream()
                        .map(OntologyInstance::getGraphUri)
                        .collect(java.util.stream.Collectors.toSet()));
        restricted.retainAll(tenantInstances);
        return restricted;
    }

    @Override
    public DatasourceRestrictions resolveDatasourceRestrictions(Subject subject, String datasourceId) {
        if (subject != null && subject.platformAdmin()) {
            return DatasourceRestrictions.none();
        }
        if (subject == null || subject.anonymous()) {
            return DatasourceRestrictions.none();
        }
        List<IamRoleAssignment> assignments = subject.servicePrincipal()
                ? assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_SERVICE, subject.id())
                : collectAssignments(subject);
        List<Resource> resourceAncestors = resolveResourceAncestors(Resource.datasource(datasourceId));

        Set<String> applicableRoleIds = new HashSet<>();
        Set<String> grantingRoleIds = new HashSet<>();
        for (IamRoleAssignment a : assignments) {
            if (!IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect()) || !matches(a, resourceAncestors)) {
                continue;
            }
            applicableRoleIds.add(a.getRoleId());
            if (roleGrantsAction(a.getRoleId(), Action.READ)) {
                grantingRoleIds.add(a.getRoleId());
            }
        }

        Set<String> deniedTables = new HashSet<>();
        Set<String> deniedColumns = new HashSet<>();
        Set<String> allowedTables = new HashSet<>();
        Set<String> allowedColumns = new HashSet<>();

        // DENY：作用域命中的角色收集表/列拒绝名单（class_pattern=表，resource_pattern=表名\u0001列名）。
        for (String roleId : applicableRoleIds) {
            for (IamPolicy p : cache.getRoleDatasourcePolicies(roleId, () -> loadDatasourcePoliciesByEffect(roleId, IamRoleAssignment.EFFECT_DENY))) {
                if (!matchesAction(p.getAction(), Action.READ)
                        || !scopeMatches(p, resourceAncestors)
                        || !conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    continue;
                }
                for (String t : splitPattern(p.getClassPattern())) {
                    deniedTables.add(t);
                }
                for (String c : splitPattern(p.getResourcePattern())) {
                    deniedColumns.add(c);
                }
            }
        }

        // ALLOW：any-grant 语义（与本体 computeRestrictions 同口径）——存在无白名单的授予角色则该维度不限。
        boolean unrestrictedTable = false;
        boolean unrestrictedColumn = false;
        for (String roleId : grantingRoleIds) {
            boolean restrictsTable = false;
            boolean restrictsColumn = false;
            for (IamPolicy p : cache.getRoleDatasourceAllowPolicies(roleId, () -> loadDatasourcePoliciesByEffect(roleId, IamRoleAssignment.EFFECT_ALLOW))) {
                if (!matchesAction(p.getAction(), Action.READ)
                        || !scopeMatches(p, resourceAncestors)
                        || !conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    continue;
                }
                for (String t : splitPattern(p.getClassPattern())) {
                    if (!"*".equals(t)) {
                        restrictsTable = true;
                        allowedTables.add(t);
                    }
                }
                for (String c : splitPattern(p.getResourcePattern())) {
                    if (!"*".equals(c)) {
                        restrictsColumn = true;
                        allowedColumns.add(c);
                    }
                }
            }
            if (!restrictsTable) {
                unrestrictedTable = true;
            }
            if (!restrictsColumn) {
                unrestrictedColumn = true;
            }
        }
        if (unrestrictedTable) {
            allowedTables = Set.of();
        }
        if (unrestrictedColumn) {
            allowedColumns = Set.of();
        }
        return new DatasourceRestrictions(deniedTables, allowedTables, deniedColumns, allowedColumns);
    }

    @Override
    public McpServerRestrictions resolveMcpServerRestrictions(Subject subject) {
        if (subject != null && subject.platformAdmin()) {
            return McpServerRestrictions.none();
        }
        // 外部 MCP 与数据侧同口径 deny-by-default：未认证 / 无任何授予 READ 的角色 → 不暴露任何服务。
        // 堵住「零数据角色用户仍能 probe/调用全部外部 MCP 服务」的横向越权。
        if (subject == null || subject.anonymous()) {
            return McpServerRestrictions.denyAll();
        }
        List<IamRoleAssignment> assignments = subject.servicePrincipal()
                ? assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_SERVICE, subject.id())
                : collectAssignments(subject);

        // 外部 MCP 服务是全局资源（无租户/组织归属），按主体的全部有效角色收集，不按资源祖先链过滤。
        Set<String> applicableRoleIds = new HashSet<>();
        Set<String> grantingRoleIds = new HashSet<>();
        for (IamRoleAssignment a : assignments) {
            if (!IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect())) {
                continue;
            }
            applicableRoleIds.add(a.getRoleId());
            if (roleGrantsAction(a.getRoleId(), Action.READ)) {
                grantingRoleIds.add(a.getRoleId());
            }
        }
        // deny-by-default：主体没有任何「授予 READ 的角色」→ 拒绝全部外部 MCP 服务（不默认放行）
        if (grantingRoleIds.isEmpty()) {
            return McpServerRestrictions.denyAll();
        }

        String delim = "\u0001";
        Set<String> deniedServers = new HashSet<>();
        Set<String> deniedTools = new HashSet<>();
        Set<String> allowedServers = new HashSet<>();
        Set<String> allowedTools = new HashSet<>();

        // DENY：resource_pattern=* 表示整个服务；否则为「服务\u0001工具」复合键。
        for (String roleId : applicableRoleIds) {
            for (IamPolicy p : cache.getRoleMcpPolicies(roleId, () -> loadMcpPolicies(roleId, IamRoleAssignment.EFFECT_DENY))) {
                if (!matchesAction(p.getAction(), Action.READ)
                        || !conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    continue;
                }
                for (String scope : splitPattern(p.getScopeId())) {
                    for (String tool : splitPattern(p.getResourcePattern())) {
                        if ("*".equals(tool)) {
                            deniedServers.add(scope);
                        } else {
                            deniedTools.add(scope + delim + tool);
                        }
                    }
                }
            }
        }

        // ALLOW：any-grant 语义（与本体/数据源同口径）。
        boolean unrestrictedServer = false;
        boolean unrestrictedTool = false;
        for (String roleId : grantingRoleIds) {
            boolean restrictsServer = false;
            boolean restrictsTool = false;
            for (IamPolicy p : cache.getRoleMcpAllowPolicies(roleId, () -> loadMcpPolicies(roleId, IamRoleAssignment.EFFECT_ALLOW))) {
                if (!matchesAction(p.getAction(), Action.READ)
                        || !conditionEvaluator.evaluate(p.getConditionJson(), subject)) {
                    continue;
                }
                for (String scope : splitPattern(p.getScopeId())) {
                    for (String tool : splitPattern(p.getResourcePattern())) {
                        if ("*".equals(tool)) {
                            restrictsServer = true;
                            allowedServers.add(scope);
                        } else {
                            restrictsTool = true;
                            allowedTools.add(scope + delim + tool);
                        }
                    }
                }
            }
            if (!restrictsServer) {
                unrestrictedServer = true;
            }
            if (!restrictsTool) {
                unrestrictedTool = true;
            }
        }
        if (unrestrictedServer) {
            allowedServers = Set.of();
        }
        if (unrestrictedTool) {
            allowedTools = Set.of();
        }
        return new McpServerRestrictions(deniedServers, allowedServers, deniedTools, allowedTools);
    }

    /** 加载某角色的 EXTERNAL_MCP 策略（服务/工具级），按 effect 过滤。 */
    private List<IamPolicy> loadMcpPolicies(String roleId, String effect) {
        Set<String> policyIds = new HashSet<>();
        for (IamRolePolicy rp : rolePolicyRepository.findByRoleId(roleId)) {
            policyIds.add(rp.getPolicyId());
        }
        if (policyIds.isEmpty()) {
            return List.of();
        }
        List<IamPolicy> result = new ArrayList<>();
        for (IamPolicy p : policyRepository.findAllById(policyIds)) {
            if (IamPolicy.RESOURCE_EXTERNAL_MCP.equals(p.getResourceType()) && effect.equals(p.getEffect())) {
                result.add(p);
            }
        }
        return result;
    }

    /** 逗号分隔清单 → 去除空白/空项。 */
    private List<String> splitPattern(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String p : pattern.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 加载某角色的 DATASOURCE 策略（表/列级），按 effect 过滤。 */
    private List<IamPolicy> loadDatasourcePoliciesByEffect(String roleId, String effect) {
        Set<String> policyIds = new HashSet<>();
        for (IamRolePolicy rp : rolePolicyRepository.findByRoleId(roleId)) {
            policyIds.add(rp.getPolicyId());
        }
        if (policyIds.isEmpty()) {
            return List.of();
        }
        List<IamPolicy> result = new ArrayList<>();
        for (IamPolicy p : policyRepository.findAllById(policyIds)) {
            if (IamPolicy.RESOURCE_DATASOURCE.equals(p.getResourceType()) && effect.equals(p.getEffect())) {
                result.add(p);
            }
        }
        return result;
    }

    private boolean roleGrantsAction(String roleId, Action action) {
        Set<Action> actions = cache.getRoleActions(roleId, () -> loadRoleActions(roleId));
        return actions.contains(action);
    }

    private Set<Action> loadRoleActions(String roleId) {
        IamRole role = roleRepository.findById(roleId).orElse(null);
        if (role != null && role.getPermissions() != null && !role.getPermissions().isBlank()) {
            Set<Action> actions = EnumSet.noneOf(Action.class);
            for (String p : role.getPermissions().split(",")) {
                try {
                    actions.add(Action.valueOf(p.trim().toUpperCase()));
                } catch (IllegalArgumentException ignored) {
                    // 忽略非法动作
                }
            }
            return actions;
        }
        return BUILTIN_ROLE_ACTIONS.getOrDefault(roleId, Collections.emptySet());
    }
}
