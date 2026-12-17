package com.ontomind.iam;

import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRoleAssignment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * IAM 授权缓存（§6.3 两段式缓存）：主体有效赋值 / 角色动作 / 角色谓词策略 / 租户归属 / 图归属 均做 TTL 缓存。
 * <p>命中缓存时，一次 decide 做到 0 DB 查询，从根上消除「每次 SPARQL 查询打 PG 解析授权」的隐患。</p>
 */
@Component
public class GrantCache {

    private final ConcurrentHashMap<String, Entry> subjects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleActions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> rolePolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleAllowPolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleDatasourcePolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleDatasourceAllowPolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleMcpPolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> roleMcpAllowPolicies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> tenantOrgs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> graphTenants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> tenantInstances = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> userSubjects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Entry> datasourceTenants = new ConcurrentHashMap<>();

    @Value("${iam.cache-ttl-ms:60000}")
    private long ttlMs;

    private record Entry(Object value, long expiresAt) {
    }

    @SuppressWarnings("unchecked")
    private <T> T get(ConcurrentHashMap<String, Entry> map, String key, Supplier<T> loader) {
        Entry e = map.get(key);
        if (e != null && e.expiresAt() > System.currentTimeMillis()) {
            return (T) e.value();
        }
        T value = loader.get();
        map.put(key, new Entry(value, System.currentTimeMillis() + ttlMs));
        return value;
    }

    public List<IamRoleAssignment> getSubjectAssignments(String subjectId, Supplier<List<IamRoleAssignment>> loader) {
        return get(subjects, subjectId, loader);
    }

    public Set<Action> getRoleActions(String roleId, Supplier<Set<Action>> loader) {
        return get(roleActions, roleId, loader);
    }

    /** 角色的 DENY PREDICATE 策略（已按 resource_type/effect 预过滤）。 */
    public List<IamPolicy> getRolePolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(rolePolicies, roleId, loader);
    }

    /** 角色的 ALLOW PREDICATE 策略（已按 resource_type/effect 预过滤），与 DENY 分桶缓存避免相互覆盖。 */
    public List<IamPolicy> getRoleAllowPolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(roleAllowPolicies, roleId, loader);
    }

    /** 角色的 DENY DATASOURCE 策略（表/列级拒绝名单）。 */
    public List<IamPolicy> getRoleDatasourcePolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(roleDatasourcePolicies, roleId, loader);
    }

    /** 角色的 ALLOW DATASOURCE 策略（表/列级允许名单）。 */
    public List<IamPolicy> getRoleDatasourceAllowPolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(roleDatasourceAllowPolicies, roleId, loader);
    }

    /** 角色的 DENY EXTERNAL_MCP 策略（服务/工具级拒绝名单）。 */
    public List<IamPolicy> getRoleMcpPolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(roleMcpPolicies, roleId, loader);
    }

    /** 角色的 ALLOW EXTERNAL_MCP 策略（服务/工具级允许名单）。 */
    public List<IamPolicy> getRoleMcpAllowPolicies(String roleId, Supplier<List<IamPolicy>> loader) {
        return get(roleMcpAllowPolicies, roleId, loader);
    }

    /** 租户 → 组织 id（未找到返回空串）。 */
    public String getTenantOrg(String tenantId, Supplier<String> loader) {
        return get(tenantOrgs, tenantId, loader);
    }

    /** 图（graphUri）→ 租户 id（未找到返回空串）。 */
    public String getGraphTenant(String graphUri, Supplier<String> loader) {
        return get(graphTenants, graphUri, loader);
    }

    /** 租户 → 该租户下所有实例 graphUri 集合。 */
    public Set<String> getTenantInstances(String tenantId, Supplier<Set<String>> loader) {
        return get(tenantInstances, tenantId, loader);
    }

    /** 数据源 id → 租户 id（未找到返回空串）。 */
    public String getDatasourceTenant(String datasourceId, Supplier<String> loader) {
        return get(datasourceTenants, datasourceId, loader);
    }

    /** 用户名 → 归一化 Subject（含属性，供 ABAC）。 */
    public Subject getUserSubject(String username, Supplier<Subject> loader) {
        return get(userSubjects, username, loader);
    }

    public void invalidateSubject(String subjectId) {
        subjects.remove(subjectId);
        // 用户名→Subject 缓存一并清空：Subject 携带 displayName/attributes（供 ABAC），
        // 用户身份/授权变更后须同步失效，避免转发（X-Ontomind-User）解析到陈旧 Subject。
        // userSubjects 体量小（按在线用户数），整表清空代价可忽略。
        userSubjects.clear();
    }

    public void invalidateRole(String roleId) {
        roleActions.remove(roleId);
        rolePolicies.remove(roleId);
        roleAllowPolicies.remove(roleId);
        roleDatasourcePolicies.remove(roleId);
        roleDatasourceAllowPolicies.remove(roleId);
        roleMcpPolicies.remove(roleId);
        roleMcpAllowPolicies.remove(roleId);
    }

    /** 租户归属变更（organization_id）时失效租户→组织、租户→实例缓存，使资源祖先链即时重算。 */
    public void invalidateTenant(String tenantId) {
        tenantOrgs.remove(tenantId);
        tenantInstances.remove(tenantId);
    }

    public void invalidateAll() {
        subjects.clear();
        roleActions.clear();
        rolePolicies.clear();
        roleAllowPolicies.clear();
        roleDatasourcePolicies.clear();
        roleDatasourceAllowPolicies.clear();
        roleMcpPolicies.clear();
        roleMcpAllowPolicies.clear();
        tenantOrgs.clear();
        graphTenants.clear();
        tenantInstances.clear();
        userSubjects.clear();
        datasourceTenants.clear();
    }
}
