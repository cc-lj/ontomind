import React, { useEffect, useState, useCallback, useMemo } from 'react';
import { Table, Button, Space, Modal, Form, Input, Select, TreeSelect, Tag, message, Popconfirm, Tabs, Typography, Card, Steps, Alert, Segmented } from 'antd';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  listOrganizations, createOrganization, updateOrganization, deleteOrganization, batchDeleteOrganizations, setOrganizationGroups,
  listRoles, createRole, updateRole, deleteRole, batchDeleteRoles,
  listPolicies, createPolicy, updatePolicy, deletePolicy, batchDeletePolicies, listGroups,
  createGroup, updateGroup, deleteGroup, batchDeleteGroups,
  listGroupRoles, setGroupRoles, listRolePolicies, setRolePolicies,
  type IamOrganization, type IamRole, type IamPolicy, type IamGroup,
} from '@/api/iam';
import { listInstances, listTenants } from '@/api/instantiation';
import { getSwrlVocabulary } from '@/api/ontology';
import { getDataSourceList, discoverTables } from '@/api/datasource';
import { getMcpServers, listMcpServerTools } from '@/api/mcpServer';

const { Title } = Typography;

const EFFECTS = [
  { value: 'ALLOW', label: '允许' },
  { value: 'DENY', label: '拒绝' },
];
const ACTION_OPTIONS = [
  { value: 'READ', label: '读' },
  { value: 'WRITE', label: '写' },
  { value: 'DELETE', label: '删除' },
];
const ACTION_LABELS: Record<string, string> = { READ: '读', WRITE: '写', DELETE: '删除', ADMIN: '管理' };

/** Tab key → Steps 序号：让顶部步骤说明随 tab 切换联动高亮 */
const TAB_TO_STEP: Record<string, number> = { org: 0, group: 1, role: 2, policy: 3 };

/** 资源匹配树节点 value 用「graphUri + 分隔符 + IRI」复合键，避免同一 IRI 跨实例联动勾选；\u0001 可落 PostgreSQL TEXT（\u0000 NUL 不行） */
const IRI_DELIM = '\u0001';

/** 格式化角色动作：READ,WRITE → 读,写 */
const formatActions = (s?: string) => (s || '').split(',').map((a) => ACTION_LABELS[a.trim()] || a.trim()).filter(Boolean).join('、');

/** IRI 短名：取 # 后的片段，否则取最后一个 / 段 */
const shortIri = (iri: string) => {
  if (!iri) return '';
  const hash = iri.lastIndexOf('#');
  if (hash >= 0) return iri.slice(hash + 1);
  const slash = iri.lastIndexOf('/');
  return slash >= 0 ? iri.slice(slash + 1) : iri;
};

const IamManagement: React.FC = () => {
  const [orgs, setOrgs] = useState<IamOrganization[]>([]);
  const [roles, setRoles] = useState<IamRole[]>([]);
  const [policies, setPolicies] = useState<IamPolicy[]>([]);
  const [instances, setInstances] = useState<any[]>([]);
  const [tenants, setTenants] = useState<any[]>([]);
  const [groups, setGroups] = useState<IamGroup[]>([]);
  const [loading, setLoading] = useState(false);
  const [orgModal, setOrgModal] = useState(false);
  const [editingOrg, setEditingOrg] = useState<IamOrganization | null>(null);
  const [policyModal, setPolicyModal] = useState(false);
  const [editingPolicy, setEditingPolicy] = useState<IamPolicy | null>(null);
  const [resourceProps, setResourceProps] = useState<{ value: string; label: string; type?: string; instanceName?: string; graphUri?: string; domain?: string }[]>([]);
  const [policyKeyword, setPolicyKeyword] = useState('');
  const [selectedPolicyKeys, setSelectedPolicyKeys] = useState<React.Key[]>([]);
  const [selectedOrgKeys, setSelectedOrgKeys] = useState<React.Key[]>([]);
  const [selectedGroupKeys, setSelectedGroupKeys] = useState<React.Key[]>([]);
  const [selectedRoleKeys, setSelectedRoleKeys] = useState<React.Key[]>([]);
  const [orgKeyword, setOrgKeyword] = useState('');
  const [orgForm] = Form.useForm();
  const [policyForm] = Form.useForm();
  const [groupForm] = Form.useForm();
  const [groupModal, setGroupModal] = useState(false);
  const [editingGroup, setEditingGroup] = useState<IamGroup | null>(null);
  const [groupKeyword, setGroupKeyword] = useState('');
  const [roleModal, setRoleModal] = useState(false);
  const [editingRole, setEditingRole] = useState<IamRole | null>(null);
  const [roleForm] = Form.useForm();
  const [roleKeyword, setRoleKeyword] = useState('');
  const [activeTab, setActiveTab] = useState('org');
  // 数据库数据策略（关系型数据源表/列级）专用状态
  const [dataSources, setDataSources] = useState<any[]>([]);
  const [policyType, setPolicyType] = useState<'ontology' | 'datasource' | 'mcp'>('ontology');
  const [dbResourceProps, setDbResourceProps] = useState<Array<{ value: string; label: string; type: 'table' | 'column'; datasourceId: string; tableName?: string; columnName?: string }>>([]);
  const [dbPolicyModal, setDbPolicyModal] = useState(false);
  const [editingDbPolicy, setEditingDbPolicy] = useState<IamPolicy | null>(null);
  const [dbPolicyForm] = Form.useForm();
  // 外部 MCP 服务（服务/工具级控制）专用状态
  const [mcpServers, setMcpServers] = useState<any[]>([]);
  const [mcpTools, setMcpTools] = useState<string[]>([]);
  const [mcpPolicyModal, setMcpPolicyModal] = useState(false);
  const [editingMcpPolicy, setEditingMcpPolicy] = useState<IamPolicy | null>(null);
  const [mcpPolicyForm] = Form.useForm();

  const fetchAll = useCallback(async () => {
    setLoading(true);
    try {
      const [o, r, p, ins, grps, tnts, dss, mss] = await Promise.all([
        listOrganizations(), listRoles(), listPolicies(), listInstances(), listGroups(), listTenants(),
        getDataSourceList({ page: 0, size: 200 }).catch(() => null),
        getMcpServers({ page: 0, size: 200 }).catch(() => null),
      ]);
      setOrgs(o || []); setRoles(r || []); setPolicies(p || []); setInstances(ins || []);
      setGroups(grps || []); setTenants(tnts || []);
      setDataSources(Array.isArray(dss) ? dss : (dss?.content || []));
      setMcpServers(Array.isArray(mss) ? mss : (mss?.content || []));
    } catch { /* handled */ }
    setLoading(false);
  }, []);

  useEffect(() => { fetchAll(); }, [fetchAll]);

  const handleOrgOk = async () => {
    try {
      const v = await orgForm.validateFields();
      const groupIds = Array.isArray(v.groupIds) ? v.groupIds : [];
      const orgData = { name: v.name, description: v.description };
      let orgId = editingOrg?.id;
      if (editingOrg) {
        await updateOrganization(editingOrg.id, orgData);
        message.success('组织更新成功');
      } else {
        const created = await createOrganization(orgData);
        orgId = created.id;
        message.success('组织创建成功');
      }
      // 全量替换语义：groupIds 为空即解绑全部（不能因空就跳过）
      if (orgId) {
        await setOrganizationGroups(orgId, groupIds);
      }
      setOrgModal(false);
      setEditingOrg(null);
      orgForm.resetFields();
      fetchAll();
    } catch { /* validation */ }
  };

  const openEditOrg = (org: IamOrganization) => {
    setEditingOrg(org);
    orgForm.resetFields();
    orgForm.setFieldsValue({
      name: org.name,
      description: org.description,
      groupIds: groups.filter((g) => g.organizationId === org.id).map((g) => g.id),
    });
    setOrgModal(true);
  };

  const handleRoleOk = async () => {
    try {
      const v = await roleForm.validateFields();
      const policyIds = Array.isArray(v.policyIds) ? v.policyIds : [];
      const dbPolicyIds = Array.isArray(v.dbPolicyIds) ? v.dbPolicyIds : [];
      const mcpPolicyIds = Array.isArray(v.mcpPolicyIds) ? v.mcpPolicyIds : [];
      const payload = { name: v.name, permissions: Array.isArray(v.permissions) ? v.permissions.join(',') : v.permissions, description: v.description };
      let roleId: string;
      if (editingRole) {
        const updated = await updateRole(editingRole.id, payload);
        roleId = updated.id;
        message.success('角色更新成功');
      } else {
        const created = await createRole(payload);
        roleId = created.id;
        message.success('角色创建成功');
      }
      // 绑定数据策略（本体 + 数据库 + 外部 MCP，全量替换）
      await setRolePolicies(roleId, [...policyIds, ...dbPolicyIds, ...mcpPolicyIds]);
      setRoleModal(false);
      setEditingRole(null);
      roleForm.resetFields();
      fetchAll();
    } catch { /* validation */ }
  };

  const openEditRole = async (role: IamRole) => {
    setEditingRole(role);
    roleForm.resetFields();
    roleForm.setFieldsValue({
      name: role.name,
      description: role.description,
      permissions: (role.permissions || '').split(',').filter(Boolean),
    });
    setRoleModal(true);
    try {
      const ps = await listRolePolicies(role.id);
      const onto = ps.filter((p) => p.resourceType !== 'DATASOURCE' && p.resourceType !== 'EXTERNAL_MCP');
      const db = ps.filter((p) => p.resourceType === 'DATASOURCE');
      const mcp = ps.filter((p) => p.resourceType === 'EXTERNAL_MCP');
      roleForm.setFieldsValue({ policyIds: onto.map((p) => p.id), dbPolicyIds: db.map((p) => p.id), mcpPolicyIds: mcp.map((p) => p.id) });
    } catch { /* handled */ }
  };

  const handlePolicyOk = async () => {
    try {
      const v = await policyForm.validateFields();
      const scopeIds = (Array.isArray(v.scopeId) ? v.scopeId : [v.scopeId]).filter(Boolean);
      const scopeId = scopeIds.length > 0 ? scopeIds.join(',') : '*';
      // 树节点 value 是「graphUri + 分隔符 + type + 分隔符 + IRI」复合键：保留复合键入库，便于列表按实例分组展示；
      // checkStrictly 下类/属性逐节点独立勾选，类型直接读复合键第 2 段，不再靠 resourceProps 反查
      // 注意：treeCheckStrictly 会强制 TreeSelect 走 labelInValue 模式，Form 回传的是 { value, label } 对象而非字符串，
      // 需先归一化成复合键字符串，否则 val.startsWith/val.split 会报「not a function」。
      const selected = (Array.isArray(v.resourcePattern) ? v.resourcePattern : [v.resourcePattern])
        .filter(Boolean)
        .map((val: any) => (typeof val === 'string' ? val : val?.value))
        .filter((val: string) => !!val && !val.startsWith('__inst__') && !val.startsWith('__type__'));
      const typeOf = (val: string) => {
        if (val === '*') return null;
        const parts = val.split(IRI_DELIM);
        return parts.length === 3 ? parts[1] : null;
      };
      const hasAll = selected.includes('*');
      // 检测每个实例是否「全选」（该类+属性的全部 IRI 都选中），全选则折叠为 graphUri\u0001\u0001* 标记
      const selectedByInst = new Map<string, Set<string>>();
      for (const val of selected) {
        if (val === '*') continue;
        const parts = val.split(IRI_DELIM);
        if (parts.length < 3) continue;
        const inst = parts[0];
        const iri = parts[2];
        if (!selectedByInst.has(inst)) selectedByInst.set(inst, new Set());
        selectedByInst.get(inst)!.add(iri);
      }
      const fullySelected = new Set<string>();
      for (const [inst, iris] of selectedByInst) {
        const total = resourceProps.filter((x) => x.graphUri === inst).length;
        if (total > 0 && iris.size >= total) fullySelected.add(inst);
      }
      const collapse = (keys: string[]) => {
        const out: string[] = [];
        const marked = new Set<string>();
        for (const k of keys) {
          if (k === '*') { out.push(k); continue; }
          const inst = k.split(IRI_DELIM)[0];
          if (fullySelected.has(inst)) {
            if (!marked.has(inst)) { out.push(`${inst}${IRI_DELIM}${IRI_DELIM}*`); marked.add(inst); }
          } else {
            out.push(k);
          }
        }
        return out;
      };
      const classIris = collapse(hasAll ? ['*'] : selected.filter((val: string) => typeOf(val) === 'class'));
      // 非「类」都归谓词级（含手输 IRI、无类型标记的情况），避免手输被丢
      const propIris = collapse(hasAll ? ['*'] : selected.filter((val: string) => typeOf(val) !== 'class'));
      const classPattern = classIris.join(',');
      const resourcePattern = propIris.join(',');
      // 「允许」模式下什么都不选 = 空白名单 = 不设防（全量可见），白名单场景应 fail-closed，直接拦下
      if ((v.effect || 'DENY') === 'ALLOW' && !classPattern && !resourcePattern) {
        message.error('「允许」模式下至少选择一类或一个属性（什么都不选等于不设防）');
        return;
      }
      // 数据策略统一作用于全部数据动作（READ/WRITE/DELETE）：被 DENY 隐藏或 ALLOW 白名单未放行的谓词，读不到也写不进/删不掉。
      // effect 决定语义：DENY=拒绝名单（勾选即隐藏，兼容「隐藏家庭住址」），ALLOW=允许名单（勾选即仅可见）。
      const payload = { ...v, scopeType: 'INSTANCE', scopeId, resourcePattern, classPattern, action: 'READ,WRITE,DELETE', resourceType: 'PREDICATE', effect: v.effect || 'DENY' };
      if (editingPolicy) {
        await updatePolicy(editingPolicy.id, payload);
        message.success('策略更新成功');
      } else {
        await createPolicy(payload);
        message.success('策略创建成功');
      }
      setPolicyModal(false);
      setEditingPolicy(null);
      policyForm.resetFields();
      setResourceProps([]);
      fetchAll();
    } catch (e: any) {
      console.error('[保存数据策略失败]', e);
      // 表单校验失败：antd 已在字段下方红字提示，这里补一个明确 toast 便于定位
      if (e && e.errorFields) {
        message.error('表单校验未通过，请检查表单中的红色提示项');
      } else {
        // API 错误已由 client 拦截器 toast，这里兜底展示运行时异常信息
        message.error(e?.message || '保存失败，请打开浏览器控制台查看错误');
      }
    }
  };

  const openEditPolicy = async (policy: IamPolicy) => {
    setEditingPolicy(policy);
    policyForm.resetFields();
    // 回显：作用域/动作按逗号拆成多选数组；资源匹配把类 + 属性合并成一个多选数组
    const classes = (policy.classPattern || '').split(',').filter(Boolean);
    const props = (policy.resourcePattern || '').split(',').filter(Boolean);
    const rawIris = Array.from(new Set([...classes, ...props]));
    policyForm.setFieldsValue({
      name: policy.name,
      effect: policy.effect || 'DENY',
      scopeId: (policy.scopeId || '').split(',').filter(Boolean),
      resourcePattern: rawIris,
    });
    setPolicyModal(true);
    // 加载所有实例库的本体 IRI 列表（多实例时按实例库分组），供资源匹配下拉回显；不清空已回显的 resourcePattern
    const realScopes = (policy.scopeId || '').split(',').filter((s) => s && s !== '*');
    if (realScopes.length > 0) {
      const loaded = await loadResourceProps(realScopes);
      // 原始 IRI → 复合键（取第一个含该 IRI 的实例），避免同 IRI 跨实例联动；全选标记 graphUri\u0001\u0001* 展开为该实例全部 IRI
      const mapped = rawIris.flatMap((iri) => {
        const parts = iri.split(IRI_DELIM);
        if (parts.length === 3 && parts[1] === '' && parts[2] === '*') {
          return loaded.filter((x) => x.graphUri === parts[0]).map((x) => `${x.graphUri}${IRI_DELIM}${x.type}${IRI_DELIM}${x.value}`);
        }
        const p = loaded.find((x) => x.value === iri);
        return [p ? `${p.graphUri}${IRI_DELIM}${p.type}${IRI_DELIM}${iri}` : iri];
      });
      policyForm.setFieldsValue({ resourcePattern: mapped });
    } else {
      setResourceProps([]);
    }
  };

  // ===== 数据库数据策略（关系型数据源表/列级） =====

  // 数据源作用域变化：保留仍选中数据源的选择，清掉被取消数据源的节点，再加载表/列。
  const handleDbScopeChange = async (datasourceIds: string[] | undefined) => {
    const prev = dbPolicyForm.getFieldValue('resourcePattern');
    const prevList = (Array.isArray(prev) ? prev : (prev != null && prev !== '' ? [prev] : []))
      .map((val: any) => (typeof val === 'string' ? val : val?.value))
      .filter(Boolean);
    const next = (datasourceIds || []).filter((u) => u && u !== '*');
    const kept = prevList.filter((val: string) => {
      if (val === '*') return true;
      const parts = val.split(IRI_DELIM);
      return parts.length >= 2 && next.includes(parts[0]);
    });
    await loadDbResourceProps(next);
    dbPolicyForm.setFieldValue('resourcePattern', kept.length > 0 ? kept : undefined);
  };

  const handleDbPolicyOk = async () => {
    try {
      const v = await dbPolicyForm.validateFields();
      const scopeIds = (Array.isArray(v.scopeId) ? v.scopeId : [v.scopeId]).filter(Boolean);
      const scopeId = scopeIds.length > 0 ? scopeIds.join(',') : '*';
      // 树节点：表=dsId\u0001表名；列=dsId\u0001表名\u0001列名（键即策略值，数据源 ID 前缀保证多数据源不混）。
      const selected = (Array.isArray(v.resourcePattern) ? v.resourcePattern : [v.resourcePattern])
        .filter(Boolean)
        .map((val: any) => (typeof val === 'string' ? val : val?.value))
        .filter((val: string) => !!val && !val.startsWith('__inst__'));
      const hasAll = selected.includes('*');
      const tableNames: string[] = [];
      const columnKeys: string[] = [];
      for (const val of selected) {
        if (val === '*') continue;
        const parts = val.split(IRI_DELIM);
        if (parts.length === 2) {
          tableNames.push(val);
        } else if (parts.length === 3) {
          columnKeys.push(val);
        }
      }
      const classPattern = hasAll ? '*' : tableNames.join(',');
      const resourcePattern = hasAll ? '*' : columnKeys.join(',');
      if ((v.effect || 'DENY') === 'ALLOW' && !classPattern && !resourcePattern) {
        message.error('「允许」模式下至少选择一张表或一列（什么都不选等于不设防）');
        return;
      }
      const payload = {
        ...v, scopeType: 'DATASOURCE', scopeId, resourcePattern, classPattern,
        action: 'READ', resourceType: 'DATASOURCE', effect: v.effect || 'DENY',
      };
      if (editingDbPolicy) {
        await updatePolicy(editingDbPolicy.id, payload);
        message.success('策略更新成功');
      } else {
        await createPolicy(payload);
        message.success('策略创建成功');
      }
      setDbPolicyModal(false);
      setEditingDbPolicy(null);
      dbPolicyForm.resetFields();
      setDbResourceProps([]);
      fetchAll();
    } catch (e: any) {
      if (e && e.errorFields) {
        message.error('表单校验未通过，请检查表单中的红色提示项');
      } else {
        message.error(e?.message || '保存失败');
      }
    }
  };

  const openEditDbPolicy = async (policy: IamPolicy) => {
    setEditingDbPolicy(policy);
    dbPolicyForm.resetFields();
    const tables = (policy.classPattern || '').split(',').filter(Boolean);
    const cols = (policy.resourcePattern || '').split(',').filter(Boolean);
    dbPolicyForm.setFieldsValue({
      name: policy.name,
      effect: policy.effect || 'DENY',
      scopeId: (policy.scopeId || '').split(',').filter(Boolean),
    });
    setDbPolicyModal(true);
    const realScopes = (policy.scopeId || '').split(',').filter((s) => s && s !== '*');
    if (realScopes.length > 0) {
      await loadDbResourceProps(realScopes);
      // 键已含数据源ID（dsId\u0001表名 / dsId\u0001表名\u0001列名），直接回填，多数据源不丢失归属
      const mapped = [...tables, ...cols].filter((v) => v !== '*');
      dbPolicyForm.setFieldsValue({ resourcePattern: mapped.length > 0 ? mapped : undefined });
    } else {
      setDbResourceProps([]);
      dbPolicyForm.setFieldsValue({ resourcePattern: ['*'] });
    }
  };

  // ===== 外部 MCP 服务（服务/工具级控制） =====

  // 服务作用域变化：加载选中服务的工具（去重合并，保留仍可用的已选工具）
  const handleMcpScopeChange = async (serverIds: string[] | undefined) => {
    const ids = (serverIds || []).filter((u) => u && u !== '*');
    const prev = mcpPolicyForm.getFieldValue('resourcePattern');
    const prevList = (Array.isArray(prev) ? prev : []).filter(Boolean) as string[];
    if (ids.length === 0) { setMcpTools([]); return; }
    const names = new Set<string>();
    await Promise.all(ids.map(async (sid) => {
      try {
        const res: any = await listMcpServerTools(sid).catch(() => null);
        const tools = res?.tools || [];
        for (const t of tools) {
          if (t?.name) names.add(t.name);
        }
      } catch { /* 单服务拉取失败跳过 */ }
    }));
    const all = Array.from(names).sort();
    setMcpTools(all);
    const kept = prevList.filter((t) => t === '*' || all.includes(t));
    mcpPolicyForm.setFieldValue('resourcePattern', kept.length > 0 ? kept : undefined);
  };

  const handleMcpPolicyOk = async () => {
    try {
      const v = await mcpPolicyForm.validateFields();
      const scopeIds = (Array.isArray(v.scopeId) ? v.scopeId : [v.scopeId]).filter(Boolean);
      const scopeId = scopeIds.length > 0 ? scopeIds.join(',') : '*';
      const tools = (Array.isArray(v.resourcePattern) ? v.resourcePattern : [v.resourcePattern]).filter(Boolean) as string[];
      const resourcePattern = tools.includes('*') ? '*' : tools.join(',');
      if ((v.effect || 'DENY') === 'ALLOW' && !resourcePattern) {
        message.error('「允许」模式下至少选择一个工具（什么都不选等于不设防）');
        return;
      }
      const payload = {
        ...v, scopeType: 'MCP_SERVER', scopeId, resourcePattern,
        classPattern: '', action: 'READ', resourceType: 'EXTERNAL_MCP', effect: v.effect || 'DENY',
      };
      if (editingMcpPolicy) {
        await updatePolicy(editingMcpPolicy.id, payload);
        message.success('策略更新成功');
      } else {
        await createPolicy(payload);
        message.success('策略创建成功');
      }
      setMcpPolicyModal(false);
      setEditingMcpPolicy(null);
      mcpPolicyForm.resetFields();
      setMcpTools([]);
      fetchAll();
    } catch (e: any) {
      if (e && e.errorFields) {
        message.error('表单校验未通过，请检查表单中的红色提示项');
      } else {
        message.error(e?.message || '保存失败');
      }
    }
  };

  const openEditMcpPolicy = async (policy: IamPolicy) => {
    setEditingMcpPolicy(policy);
    mcpPolicyForm.resetFields();
    const scopes = (policy.scopeId || '').split(',').filter(Boolean);
    const tools = (policy.resourcePattern || '').split(',').filter(Boolean);
    mcpPolicyForm.setFieldsValue({
      name: policy.name,
      effect: policy.effect || 'DENY',
      scopeId: scopes,
      resourcePattern: tools,
    });
    setMcpPolicyModal(true);
    const realScopes = scopes.filter((s) => s && s !== '*');
    if (realScopes.length > 0) {
      await handleMcpScopeChange(realScopes);
    } else {
      setMcpTools([]);
    }
  };

  const handleBatchDeletePolicies = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedPolicyKeys.length} 个策略吗？内置策略会直接删除，自定义策略如有角色引用会失败。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeletePolicies(selectedPolicyKeys as string[]);
          message.success(`成功删除 ${selectedPolicyKeys.length} 个策略`);
          setSelectedPolicyKeys([]);
          fetchAll();
        } catch { /* handled */ }
      },
    });
  };

  const handleBatchDeleteOrgs = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedOrgKeys.length} 个组织吗？组织下有租户或组时会失败。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteOrganizations(selectedOrgKeys as string[]);
          message.success(`成功删除 ${selectedOrgKeys.length} 个组织`);
          setSelectedOrgKeys([]);
          fetchAll();
        } catch { /* handled */ }
      },
    });
  };

  const handleBatchDeleteGroups = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedGroupKeys.length} 个组吗？组下有成员时会失败。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteGroups(selectedGroupKeys as string[]);
          message.success(`成功删除 ${selectedGroupKeys.length} 个组`);
          setSelectedGroupKeys([]);
          fetchAll();
        } catch { /* handled */ }
      },
    });
  };

  const handleBatchDeleteRoles = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRoleKeys.length} 个角色吗？内置角色或已被组引用的角色会失败。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteRoles(selectedRoleKeys as string[]);
          message.success(`成功删除 ${selectedRoleKeys.length} 个角色`);
          setSelectedRoleKeys([]);
          fetchAll();
        } catch { /* handled */ }
      },
    });
  };

  // 加载选中实例库的词汇表（不清理已选 IRI），供资源匹配下拉分组展示；返回加载结果供回显映射
  const loadResourceProps = async (graphUris: string[] | undefined) => {
    if (!graphUris || graphUris.length === 0) { setResourceProps([]); return []; }
    // '*' 代表全部实例库，无具体词汇表；过滤后逐个实例加载「类 + 属性」
    const uris = graphUris.filter((u) => u !== '*');
    if (uris.length === 0) { setResourceProps([]); return []; }
    const all: { value: string; label: string; type?: string; instanceName?: string; graphUri?: string; domain?: string }[] = [];
    // 按 ontologyId 分组：多个实例库共享同一本体时只拉一次词汇表，再并发请求各本体，避免 N 次串行请求拖慢编辑弹窗
    const instByOntology = new Map<string, { uri: string; inst: any }[]>();
    for (const uri of uris) {
      const inst = instances.find((i) => i.graphUri === uri);
      if (!inst?.ontologyId) continue;
      const list = instByOntology.get(inst.ontologyId) ?? [];
      list.push({ uri, inst });
      instByOntology.set(inst.ontologyId, list);
    }
    const vocabByOntology = new Map<string, any | null>();
    await Promise.all([...instByOntology.keys()].map(async (ontologyId) => {
      try {
        vocabByOntology.set(ontologyId, await getSwrlVocabulary(ontologyId));
      } catch {
        vocabByOntology.set(ontologyId, null); // 该本体拉取失败，跳过
      }
    }));
    for (const [ontologyId, entries] of instByOntology) {
      const vocab = vocabByOntology.get(ontologyId);
      if (!vocab) continue;
      for (const { uri, inst } of entries) {
        const tenantName = tenants.find((t) => t.id === inst.tenantId)?.name;
        const instName = tenantName ? `${inst.name || uri} · ${tenantName}` : (inst.name || uri);
        const push = (items: any[], type: string, typeLabel: string) => {
          (items || []).filter((x: any) => x?.iri).forEach((x: any) => {
            all.push({
              value: x.iri,
              label: `${x.label || x.shortName || x.iri} · ${instName}（${typeLabel}）`,
              type, instanceName: instName, graphUri: uri,
              domain: x.domain || undefined,
            });
          });
        };
        push(vocab.classes, 'class', '类');
        push(vocab.objectProperties, 'objectProperty', '对象属性');
        push(vocab.dataProperties, 'dataProperty', '数据属性');
      }
    }
    setResourceProps(all);
    return all;
  };

  // 作用域变化：保留仍选中实例库的选择，仅清掉被取消实例库的选择，再加载新作用域词汇表
  const handleScopeChange = async (graphUris: string[] | undefined) => {
    const prev = policyForm.getFieldValue('resourcePattern');
    // treeCheckStrictly 会强制 labelInValue 模式，prev 里是 { value, label } 对象，先归一化成字符串再 split
    const prevList = (Array.isArray(prev) ? prev : (prev != null && prev !== '' ? [prev] : []))
      .map((val: any) => (typeof val === 'string' ? val : val?.value))
      .filter(Boolean);
    const next = (graphUris || []).filter((u) => u && u !== '*');
    // 复合键首段是 graphUri：仍选中的实例保留，被取消实例（及无法定位实例的手输 IRI）丢弃
    const kept = prevList.filter((val: string) => {
      if (val === '*') return true;
      const parts = val.split(IRI_DELIM);
      if (parts.length < 3) return false;
      return next.includes(parts[0]);
    });
    await loadResourceProps(graphUris);
    policyForm.setFieldValue('resourcePattern', kept.length > 0 ? kept : undefined);
  };

  const handleGroupOk = async () => {
    try {
      const v = await groupForm.validateFields();
      const roleIds = Array.isArray(v.roleIds) ? v.roleIds : [];
      // 组不再向上关联组织：后端默认归入默认组织，组织侧经「关联组」向下挂组
      const groupData = { name: v.name, description: v.description };
      let groupId: string;
      if (editingGroup) {
        const updated = await updateGroup(editingGroup.id, groupData);
        groupId = updated.id;
        message.success('组更新成功');
      } else {
        const created = await createGroup(groupData);
        groupId = created.id;
        message.success('组创建成功');
      }
      // 角色配置全量替换（空=清空该组角色）
      await setGroupRoles(groupId, roleIds);
      setGroupModal(false);
      setEditingGroup(null);
      groupForm.resetFields();
      fetchAll();
    } catch { /* validation */ }
  };

  const openEditGroup = async (g: IamGroup) => {
    setEditingGroup(g);
    groupForm.resetFields();
    groupForm.setFieldsValue({
      name: g.name,
      description: g.description,
    });
    setGroupModal(true);
    try {
      const rs = await listGroupRoles(g.id);
      groupForm.setFieldsValue({ roleIds: rs.map((r) => r.id) });
    } catch { /* handled */ }
  };

  const instanceName = (graphUri: string) => {
    if (graphUri === '*') return '全部实例库';
    const inst = instances.find((i) => i.graphUri === graphUri);
    if (!inst) return graphUri;
    const base = inst.name || graphUri;
    const tn = tenants.find((t) => t.id === inst.tenantId)?.name;
    return tn ? `${base} · ${tn}` : base;
  };
  const instanceOptions = instances.map((i: any) => {
    const base = i.name || i.graphUri;
    const tn = tenants.find((t) => t.id === i.tenantId)?.name;
    return {
      value: i.graphUri,
      label: tn ? `${base} · ${tn}` : base,
    };
  });

  // 资源匹配树：本体实例 → 本体类（其数据/对象属性作为子项）→ 未归属属性。
  // 类与属性逐节点独立勾选（checkStrictly）：选类=类级脱敏，选属性=谓词级脱敏，二者不联动，避免级联误扩大。
  // useMemo：树构建含按 domain 归类的嵌套 filter（O(属性²)），仅在 resourceProps 变化时重建，避免搜索框每次输入都重算。
  const resourceTreeData = useMemo(() => {
    const distinctResourceScopes = Array.from(new Set(resourceProps.map((p) => p.graphUri).filter(Boolean) as string[]));
    const leafNode = (p: { value: string; label: string; type?: string; graphUri?: string; domain?: string }) => ({
      title: p.label,
      value: `${p.graphUri}${IRI_DELIM}${p.type}${IRI_DELIM}${p.value}`,
      // 多域属性同 IRI 会出现在多个类下：key 追加 domain 保证唯一，value 仍保持同一 IRI（谓词级按 IRI 去重）
      key: `${p.graphUri}${IRI_DELIM}${p.type}${IRI_DELIM}${p.value}${p.domain ? `${IRI_DELIM}${p.domain}` : ''}`,
      isLeaf: true,
    });
    return [
      { title: '全部（*）', value: '*', key: '*', isLeaf: true },
      ...distinctResourceScopes.map((graphUri) => {
        const instProps = resourceProps.filter((p) => p.graphUri === graphUri);
        const instName = instProps[0]?.instanceName || graphUri;
        const classes = instProps.filter((p) => p.type === 'class');
        const classIris = new Set(classes.map((c) => c.value));
        // 属性归到其 domain 命中的类下；无 domain 或 domain 未命中本实例类的属性归「未归属属性」
        const unowned = instProps.filter((p) => p.type !== 'class' && (!p.domain || !classIris.has(p.domain)));
        return {
          title: instName,
          value: `__inst__${graphUri}`,
          key: `__inst__${graphUri}`,
          checkable: false,
          children: [
            ...classes.map((cls) => {
              const kids = instProps.filter((p) => p.type !== 'class' && p.domain === cls.value);
              return {
                title: cls.label,
                value: `${cls.graphUri}${IRI_DELIM}${cls.type}${IRI_DELIM}${cls.value}`,
                key: `${cls.graphUri}${IRI_DELIM}${cls.type}${IRI_DELIM}${cls.value}`,
                ...(kids.length > 0 ? { children: kids.map(leafNode) } : { isLeaf: true }),
              };
            }),
            ...(unowned.length > 0 ? [{
              title: '未归属属性',
              value: `__type__${graphUri}__unowned`,
              key: `__type__${graphUri}__unowned`,
              checkable: false,
              children: unowned.map(leafNode),
            }] : []),
          ],
        };
      }),
    ];
  }, [resourceProps]);

  // 加载选中数据源的表/列（供数据库数据策略资源树）。表节点 value=数据源ID\u0001table\u0001表名，列 value=数据源ID\u0001column\u0001表名\u0001列名。
  const loadDbResourceProps = async (datasourceIds: string[]) => {
    if (!datasourceIds || datasourceIds.length === 0) { setDbResourceProps([]); return; }
    const all: Array<{ value: string; label: string; type: 'table' | 'column'; datasourceId: string; tableName?: string; columnName?: string }> = [];
    await Promise.all(datasourceIds.map(async (dsId) => {
      try {
        const ds = dataSources.find((d) => d.id === dsId);
        const dsName = ds?.name || dsId;
        const tables: any = await discoverTables(dsId).catch(() => []);
        const tblList = Array.isArray(tables) ? tables : (tables?.content || []);
        for (const tbl of tblList) {
          const tableName = tbl.tableName || tbl.name;
          if (!tableName) continue;
          all.push({ value: `${dsId}${IRI_DELIM}${tableName}`, label: `${tableName} · ${dsName}`, type: 'table', datasourceId: dsId, tableName });
          const cols = tbl.columns || [];
          for (const col of cols) {
            const colName = col.name;
            if (!colName) continue;
            all.push({ value: `${dsId}${IRI_DELIM}${tableName}${IRI_DELIM}${colName}`, label: `${colName}`, type: 'column', datasourceId: dsId, tableName, columnName: colName });
          }
        }
      } catch { /* 单数据源拉取失败跳过 */ }
    }));
    setDbResourceProps(all);
  };

  // 数据库数据策略资源树：数据源 → 表 → 列（checkStrictly，表与列独立勾选）。
  const dbResourceTreeData = useMemo(() => {
    const distinctDs = Array.from(new Set(dbResourceProps.map((p) => p.datasourceId)));
    return [
      { title: '全部（*）', value: '*', key: '*', isLeaf: true },
      ...distinctDs.map((dsId) => {
        const ds = dataSources.find((d) => d.id === dsId);
        const dsName = ds?.name || dsId;
        const tables = dbResourceProps.filter((p) => p.datasourceId === dsId && p.type === 'table');
        return {
          title: dsName,
          value: `__inst__${dsId}`,
          key: `__inst__${dsId}`,
          checkable: false,
          children: tables.map((tbl) => {
            const cols = dbResourceProps.filter((p) => p.datasourceId === dsId && p.type === 'column' && p.tableName === tbl.tableName);
            return {
              title: tbl.tableName,
              value: tbl.value,
              key: tbl.value,
              ...(cols.length > 0 ? { children: cols.map((col) => ({ title: col.columnName, value: col.value, key: col.value, isLeaf: true })) } : { isLeaf: true }),
            };
          }),
        };
      }),
    ];
  }, [dbResourceProps, dataSources]);

  /** 数据源名称（供数据库数据策略列表回显与搜索） */
  const datasourceName = (id: string) => dataSources.find((d) => d.id === id)?.name || id;
  const mcpServerName = (id: string) => mcpServers.find((s) => s.id === id)?.name || id;

  const filteredPolicies = policies.filter((p) => {
    if (!policyKeyword) return true;
    const kw = policyKeyword.toLowerCase();
    // 数据库/外部 MCP 策略按 scopeId 展开成名称一并参与搜索
    const scopeNames = (p.scopeId || '').split(',').filter(Boolean)
      .map((id) => (p.resourceType === 'DATASOURCE' ? datasourceName(id.trim())
        : p.resourceType === 'EXTERNAL_MCP' ? mcpServerName(id.trim()) : id.trim()))
      .join('、');
    return [p.name, p.scopeId, scopeNames, p.scopeType, p.action, p.resourcePattern, p.effect]
      .some((s) => (s || '').toLowerCase().includes(kw));
  });
  const ontologyPolicies = filteredPolicies.filter((p) => p.resourceType !== 'DATASOURCE' && p.resourceType !== 'EXTERNAL_MCP');
  const datasourcePolicies = filteredPolicies.filter((p) => p.resourceType === 'DATASOURCE');
  const mcpPolicies = filteredPolicies.filter((p) => p.resourceType === 'EXTERNAL_MCP');
  const filteredOrgs = orgs.filter((o) => {
    if (!orgKeyword) return true;
    const kw = orgKeyword.toLowerCase();
    return [o.name, o.description].some((s) => (s || '').toLowerCase().includes(kw));
  });
  const filteredGroups = groups.filter((g) => {
    if (!groupKeyword) return true;
    const kw = groupKeyword.toLowerCase();
    return [g.name, g.description].some((s) => (s || '').toLowerCase().includes(kw));
  });
  const filteredRoles = roles.filter((r) => {
    if (!roleKeyword) return true;
    const kw = roleKeyword.toLowerCase();
    return [r.name, r.description, r.permissions, ...(r.policyNames || [])]
      .some((s) => (s || '').toLowerCase().includes(kw));
  });

  const roleColumns = [
    { title: '数据角色', dataIndex: 'name', width: 200, ellipsis: true },
    { title: '权限', dataIndex: 'permissions', width: 160, render: (v: string) => <Tag color="geekblue">{formatActions(v) || '—'}</Tag> },
    { title: '绑定策略', dataIndex: 'policyNames', width: 220, ellipsis: true, render: (v: string[]) => (v && v.length > 0) ? v.map((n) => <Tag key={n}>{n}</Tag>) : '—' },
    { title: '描述', dataIndex: 'description', ellipsis: true },
    {
      title: '操作', key: 'action', width: 140,
      render: (_: any, r: IamRole) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditRole(r)}>编辑</Button>
          {!r.isBuiltin && (
            <Popconfirm title="删除此角色？" onConfirm={async () => { await deleteRole(r.id); message.success('已删除'); fetchAll(); }}>
              <Button type="link" size="small" danger>删除</Button>
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ];

  const orgColumns = [
    { title: '名称', dataIndex: 'name', ellipsis: true },
    { title: '关联组', dataIndex: 'groupNames', width: 200, ellipsis: true, render: (v: string[]) => (v && v.length > 0) ? v.map((n) => <Tag key={n}>{n}</Tag>) : '—' },
    { title: '描述', dataIndex: 'description', ellipsis: true },
    {
      title: '操作', key: 'action', width: 160,
      render: (_: any, o: IamOrganization) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditOrg(o)}>编辑</Button>
          <Popconfirm title="删除此组织？" onConfirm={async () => { await deleteOrganization(o.id); message.success('已删除'); fetchAll(); }}>
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const groupColumns = [
    { title: '名称', dataIndex: 'name', width: 200, ellipsis: true },
    { title: '关联角色', dataIndex: 'roleNames', width: 200, ellipsis: true, render: (v: string[]) => (v && v.length > 0) ? v.map((n) => <Tag key={n}>{n}</Tag>) : '—' },
    { title: '描述', dataIndex: 'description', width: 300, ellipsis: true },
    {
      title: '操作', key: 'action', width: 140,
      render: (_: any, g: IamGroup) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditGroup(g)}>编辑</Button>
          <Popconfirm title="删除此组？" onConfirm={async () => { await deleteGroup(g.id); message.success('已删除'); fetchAll(); }}>
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const policyColumns = [
    { title: '名称', dataIndex: 'name', ellipsis: true, render: (v: string, r: IamPolicy) => r.isBuiltin ? <>{v} <Tag color="blue">内置</Tag></> : v },
    { title: '语义', dataIndex: 'effect', width: 90, render: (v: string) => v === 'ALLOW' ? <Tag color="green">允许</Tag> : <Tag color="orange">拒绝</Tag> },
    { title: '实例库', dataIndex: 'scopeId', ellipsis: true, render: (v: string) => (v || '').split(',').filter(Boolean).map((uri) => instanceName(uri.trim())).join('、') || '—' },
    { title: '资源匹配', dataIndex: 'resourcePattern', render: (_: any, r: IamPolicy) => {
      const values = [...(r.classPattern || '').split(','), ...(r.resourcePattern || '').split(',')].filter(Boolean);
      if (values.length === 0) return '—';
      if (values.includes('*')) return '全部（*）';
      // 按实例分组；标记 graphUri\u0001\u0001* 表示「全选」
      const TYPE_LABELS: [string, string][] = [['class', '类'], ['objectProperty', '对象属性'], ['dataProperty', '数据属性']];
      const byInst = new Map<string, { all: boolean; types: Map<string, string[]> }>();
      for (const val of values) {
        const parts = val.split(IRI_DELIM);
        const inst = parts.length >= 2 ? instanceName(parts[0]) : '';
        const type = parts.length >= 3 ? parts[1] : '';
        const iri = shortIri(parts[parts.length - 1]);
        const isAll = parts.length === 3 && parts[1] === '' && parts[2] === '*';
        if (!byInst.has(inst)) byInst.set(inst, { all: false, types: new Map() });
        const g = byInst.get(inst)!;
        if (isAll) { g.all = true; continue; }
        const arr = g.types.get(type) || [];
        arr.push(iri);
        g.types.set(type, arr);
      }
      // 全选实例（短）用「、」连在一行；详细实例换行
      const allNames: string[] = [];
      const detailedBlocks: string[] = [];
      byInst.forEach((g, inst) => {
        if (g.all) { allNames.push(`${inst}(全部IRI)`); return; }
        const lines: string[] = [];
        if (inst) lines.push(`${inst}：`);
        for (const [type, label] of TYPE_LABELS) {
          const iris = g.types.get(type);
          if (iris && iris.length) lines.push(`  ${label}：${iris.join('、')}`);
        }
        const untyped = g.types.get('');
        if (untyped && untyped.length) lines.push(`  ${untyped.join('、')}`);
        detailedBlocks.push(lines.join('\n'));
      });
      const out: string[] = [];
      if (allNames.length) out.push(allNames.join('、'));
      out.push(...detailedBlocks);
      return <div style={{ whiteSpace: 'pre-line' }}>{out.join('\n')}</div>;
    } },
    {
      title: '操作', key: 'action', width: 140,
      render: (_: any, r: IamPolicy) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditPolicy(r)}>编辑</Button>
          <Popconfirm title="删除此策略？" onConfirm={async () => { await deletePolicy(r.id); message.success('已删除'); fetchAll(); }}>
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const dbPolicyColumns = [
    { title: '名称', dataIndex: 'name', ellipsis: true, render: (v: string, r: IamPolicy) => r.isBuiltin ? <>{v} <Tag color="blue">内置</Tag></> : v },
    { title: '语义', dataIndex: 'effect', width: 90, render: (v: string) => v === 'ALLOW' ? <Tag color="green">允许</Tag> : <Tag color="orange">拒绝</Tag> },
    { title: '数据源', dataIndex: 'scopeId', ellipsis: true, render: (v: string) => (v || '').split(',').filter(Boolean).map((id) => datasourceName(id.trim())).join('、') || '—' },
    {
      title: '资源匹配', dataIndex: 'resourcePattern',
      render: (_: any, r: IamPolicy) => {
        const tables = (r.classPattern || '').split(',').filter(Boolean);
        const cols = (r.resourcePattern || '').split(',').filter(Boolean);
        if (tables.includes('*') && cols.includes('*')) return '全部（*）';
        // 键为 dsId\u0001表名 / dsId\u0001表名\u0001列名，展示时去掉数据源ID段
        const shortKey = (k: string) => k.split(IRI_DELIM).slice(1).join('.');
        const lines: string[] = [];
        if (tables.length && !tables.includes('*')) lines.push(`表：${tables.map(shortKey).join('、')}`);
        if (cols.length && !cols.includes('*')) lines.push(`列：${cols.map(shortKey).join('、')}`);
        return <div style={{ whiteSpace: 'pre-line' }}>{lines.join('\n') || '—'}</div>;
      },
    },
    {
      title: '操作', key: 'action', width: 140,
      render: (_: any, r: IamPolicy) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditDbPolicy(r)}>编辑</Button>
          <Popconfirm title="删除此策略？" onConfirm={async () => { await deletePolicy(r.id); message.success('已删除'); fetchAll(); }}>
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const mcpPolicyColumns = [
    { title: '名称', dataIndex: 'name', ellipsis: true, render: (v: string, r: IamPolicy) => r.isBuiltin ? <>{v} <Tag color="blue">内置</Tag></> : v },
    { title: '语义', dataIndex: 'effect', width: 90, render: (v: string) => v === 'ALLOW' ? <Tag color="green">允许</Tag> : <Tag color="orange">拒绝</Tag> },
    { title: '服务', dataIndex: 'scopeId', ellipsis: true, render: (v: string) => (v || '').split(',').filter(Boolean).map((id) => id.trim() === '*' ? '全部服务' : mcpServerName(id.trim())).join('、') || '—' },
    { title: '工具', dataIndex: 'resourcePattern', ellipsis: true, render: (v: string) => {
      const tools = (v || '').split(',').filter(Boolean);
      return tools.length === 0 ? '—' : (tools.includes('*') ? '全部工具（*）' : tools.join('、'));
    } },
    {
      title: '操作', key: 'action', width: 140,
      render: (_: any, r: IamPolicy) => (
        <Space size={0}>
          <Button type="link" size="small" onClick={() => openEditMcpPolicy(r)}>编辑</Button>
          <Popconfirm title="删除此策略？" onConfirm={async () => { await deletePolicy(r.id); message.success('已删除'); fetchAll(); }}>
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Title level={4} style={{ margin: 0 }}>权限管理</Title>
          <Typography.Text type="secondary" style={{ fontSize: 13 }}>组织 → 组 → 角色授权 → 数据策略</Typography.Text>
        </div>
        <Button icon={<ReloadOutlined />} onClick={fetchAll}>刷新</Button>
      </div>

      <Card size="small" style={{ marginBottom: 16 }}>
        <Steps
          size="small"
          current={TAB_TO_STEP[activeTab] ?? 0}
          items={[
            { title: '建组织', description: '【可选】系统已内置「默认组织」，多组织隔离时才需新建（如示范中学）' },
            { title: '建组', description: '【必选】建组并添加成员，角色授权挂在组上（可复用内置「默认组」）' },
            { title: '配置角色', description: '【必选】给组配置数据角色，决定该组成员能读/写什么' },
            { title: '绑定策略', description: '【可选】给角色绑定数据策略，按谓词/字段收放权限' },
          ]}
        />
        <Alert
          style={{ marginTop: 8 }}
          type="info"
          showIcon
          message="配置示例：让「高三年级组」的老师只能读「学生成绩库」，但看不到家庭住址"
          description={
            <div style={{ lineHeight: 1.9 }}>
              <div>① <b>建组织</b>（可选）：组织页新增「示范中学」；或用内置「默认组织」。</div>
              <div>② <b>建组</b>（必选）：组页新增「高三年级组」→ 归属「示范中学」→ 点「成员」添加王老师、李老师。可复用内置「默认组」，但要按部门收窄就需建组。</div>
              <div>③ <b>配置角色</b>（必选）：组页给「高三年级组」点「配置角色」→ 勾选 instance_reader（只读）。该组成员即可读所属组织下的数据。</div>
              <div>④ <b>绑定策略</b>（可选）：数据策略页先建好「隐藏家庭住址」策略，再到角色页给 instance_reader 点「绑定策略」勾选它，即可字段级收放。</div>
              <div style={{ color: '#8c8c8c' }}>核心必选链路是「建组 + 配置角色」，组织与策略按需可选。升级后所有存量用户已自动归入「默认组」并具备组织级访问权限；以上是「按组收窄到指定数据范围」的典型做法。</div>
            </div>
          }
        />
      </Card>

      <Tabs
        activeKey={activeTab}
        onChange={setActiveTab}
        items={[
          {
            key: 'org',
            label: '组织',
            children: (
              <div>
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 12 }}>
                  <Space>
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingOrg(null); orgForm.resetFields(); setOrgModal(true); }}>新增组织</Button>
                    {selectedOrgKeys.length > 0 && (
                      <Button danger onClick={handleBatchDeleteOrgs}>批量删除 ({selectedOrgKeys.length})</Button>
                    )}
                  </Space>
                  <Input.Search placeholder="搜索组织名称" allowClear style={{ width: 280 }} onChange={(e) => setOrgKeyword(e.target.value)} />
                </div>
                <Table rowKey="id" columns={orgColumns} dataSource={filteredOrgs} loading={loading} pagination={false} size="small"
                  rowSelection={{ selectedRowKeys: selectedOrgKeys, onChange: setSelectedOrgKeys }} />
              </div>
            ),
          },
          {
            key: 'group',
            label: '组',
            children: (
              <div>
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 12 }}>
                  <Space>
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingGroup(null); groupForm.resetFields(); setGroupModal(true); }}>新增组</Button>
                    {selectedGroupKeys.length > 0 && (
                      <Button danger onClick={handleBatchDeleteGroups}>批量删除 ({selectedGroupKeys.length})</Button>
                    )}
                  </Space>
                  <Input.Search placeholder="搜索组名称" allowClear style={{ width: 280 }} onChange={(e) => setGroupKeyword(e.target.value)} />
                </div>
                <Table rowKey="id" columns={groupColumns} dataSource={filteredGroups} loading={loading} pagination={false} size="small"
                  rowSelection={{ selectedRowKeys: selectedGroupKeys, onChange: setSelectedGroupKeys }} />
              </div>
            ),
          },
          {
            key: 'role',
            label: '角色授权',
            children: (
              <div>
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 12 }}>
                  <Space>
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingRole(null); roleForm.resetFields(); setRoleModal(true); }}>新增角色</Button>
                    {selectedRoleKeys.length > 0 && (
                      <Button danger onClick={handleBatchDeleteRoles}>批量删除 ({selectedRoleKeys.length})</Button>
                    )}
                  </Space>
                  <Input.Search placeholder="搜索角色 / 权限 / 绑定策略" allowClear style={{ width: 280 }} onChange={(e) => setRoleKeyword(e.target.value)} />
                </div>
                <Table rowKey="id" columns={roleColumns} dataSource={filteredRoles} loading={loading} pagination={false} size="small"
                  rowSelection={{ selectedRowKeys: selectedRoleKeys, onChange: setSelectedRoleKeys }} />
              </div>
            ),
          },
          {
            key: 'policy',
            label: '数据策略',
            children: (
              <div>
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 12 }}>
                  <Space>
                    <Segmented
                      value={policyType}
                      onChange={(v) => { setPolicyType(v as 'ontology' | 'datasource' | 'mcp'); setSelectedPolicyKeys([]); }}
                      options={[
                        { value: 'ontology', label: '本体数据策略' },
                        { value: 'datasource', label: '数据库数据策略' },
                        { value: 'mcp', label: '外部 MCP 服务' },
                      ]}
                    />
                    {policyType === 'ontology' ? (
                      <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingPolicy(null); policyForm.resetFields(); setResourceProps([]); setPolicyModal(true); }}>新增本体策略</Button>
                    ) : policyType === 'datasource' ? (
                      <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingDbPolicy(null); dbPolicyForm.resetFields(); setDbResourceProps([]); setDbPolicyModal(true); }}>新增数据库策略</Button>
                    ) : (
                      <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditingMcpPolicy(null); mcpPolicyForm.resetFields(); setMcpTools([]); setMcpPolicyModal(true); }}>新增外部 MCP 策略</Button>
                    )}
                    {selectedPolicyKeys.length > 0 && (
                      <Button danger onClick={handleBatchDeletePolicies}>批量删除 ({selectedPolicyKeys.length})</Button>
                    )}
                  </Space>
                  <Input.Search placeholder="搜索名称 / 数据源 / 服务 / 资源匹配" allowClear style={{ width: 280 }} onChange={(e) => setPolicyKeyword(e.target.value)} />
                </div>
                {policyType === 'ontology' ? (
                  <Table rowKey="id" columns={policyColumns} dataSource={ontologyPolicies} loading={loading}
                    rowSelection={{ selectedRowKeys: selectedPolicyKeys, onChange: setSelectedPolicyKeys }}
                    pagination={{ defaultPageSize: 10, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }} size="small" />
                ) : policyType === 'datasource' ? (
                  <Table rowKey="id" columns={dbPolicyColumns} dataSource={datasourcePolicies} loading={loading}
                    rowSelection={{ selectedRowKeys: selectedPolicyKeys, onChange: setSelectedPolicyKeys }}
                    pagination={{ defaultPageSize: 10, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }} size="small" />
                ) : (
                  <Table rowKey="id" columns={mcpPolicyColumns} dataSource={mcpPolicies} loading={loading}
                    rowSelection={{ selectedRowKeys: selectedPolicyKeys, onChange: setSelectedPolicyKeys }}
                    pagination={{ defaultPageSize: 10, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }} size="small" />
                )}
              </div>
            ),
          },
        ]}
      />

      {/* 组织 Modal */}
      <Modal title={editingOrg ? '编辑组织' : '新增组织'} open={orgModal} onOk={handleOrgOk} onCancel={() => { setOrgModal(false); setEditingOrg(null); }} destroyOnClose>
        <Form form={orgForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="组织名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：示范中学" maxLength={100} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input.TextArea rows={2} maxLength={500} /></Form.Item>
          <Form.Item name="groupIds" label="关联组（可多选，把已有组挂到该组织下）">
            <Select mode="multiple" maxTagCount="responsive" showSearch optionFilterProp="label" placeholder="选择要关联的组" options={groups.filter((g) => g.organizationId === 'default-org' || (editingOrg != null && g.organizationId === editingOrg.id)).map((g) => ({ value: g.id, label: g.name }))} />
          </Form.Item>
        </Form>
      </Modal>

      {/* 角色 Modal */}
      <Modal title={editingRole ? '编辑角色' : '新增角色'} open={roleModal} onOk={handleRoleOk} onCancel={() => { setRoleModal(false); setEditingRole(null); }} destroyOnClose>
        <Form form={roleForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="角色名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：数据分析师" maxLength={100} disabled={!!editingRole?.isBuiltin} />
          </Form.Item>
          <Form.Item name="permissions" label="权限（可多选，选填）">
            <Select mode="multiple" options={ACTION_OPTIONS} placeholder="选择该角色拥有的动作" />
          </Form.Item>
          <Form.Item name="policyIds" label="本体数据策略（可多选，选填）">
            <Select mode="multiple" maxTagCount="responsive" placeholder="选择要绑定的本体数据策略" options={policies.filter((p) => p.resourceType !== 'DATASOURCE' && p.resourceType !== 'EXTERNAL_MCP').map((p) => ({ value: p.id, label: p.name }))} />
          </Form.Item>
          <Form.Item name="dbPolicyIds" label="数据库数据策略（可多选，选填）">
            <Select mode="multiple" maxTagCount="responsive" placeholder="选择要绑定的数据库数据策略" options={policies.filter((p) => p.resourceType === 'DATASOURCE').map((p) => ({ value: p.id, label: p.name }))} />
          </Form.Item>
          <Form.Item name="mcpPolicyIds" label="外部 MCP 服务策略（可多选，选填）">
            <Select mode="multiple" maxTagCount="responsive" placeholder="选择要绑定的外部 MCP 服务策略" options={policies.filter((p) => p.resourceType === 'EXTERNAL_MCP').map((p) => ({ value: p.id, label: p.name }))} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input.TextArea rows={2} maxLength={500} /></Form.Item>
        </Form>
      </Modal>

      {/* 组 Modal */}
      <Modal title={editingGroup ? '编辑组' : '新增组'} open={groupModal} onOk={handleGroupOk} onCancel={() => { setGroupModal(false); setEditingGroup(null); }} destroyOnClose>
        <Form form={groupForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="组名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：高三年级组" maxLength={100} />
          </Form.Item>
          <Form.Item name="roleIds" label="关联角色（可多选）">
            <Select mode="multiple" maxTagCount="responsive" placeholder="选择要配置的角色" options={roles.map((r) => ({ value: r.id, label: `${r.name} · ${formatActions(r.permissions)}` }))} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input.TextArea rows={2} maxLength={500} /></Form.Item>
        </Form>
      </Modal>

      {/* 策略 Modal */}
      <Modal title={editingPolicy ? '编辑数据策略' : '新增数据策略'} open={policyModal} onOk={handlePolicyOk} onCancel={() => { setPolicyModal(false); setEditingPolicy(null); setResourceProps([]); }} destroyOnClose>
        <Form form={policyForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="策略名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：隐藏家庭住址字段 / 仅开放成绩字段" maxLength={100} />
          </Form.Item>
          <Form.Item name="effect" label="策略语义" initialValue="DENY" rules={[{ required: true, message: '请选择语义' }]}>
            <Select
              options={[
                { value: 'DENY', label: '拒绝（勾选的类/属性将被隐藏）' },
                { value: 'ALLOW', label: '允许（仅勾选的类/属性可见）' },
              ]}
              placeholder="选择语义"
            />
          </Form.Item>
          <Form.Item name="scopeId" label="实例库（本体实例，可多选，*=全部实例库）">
            <Select
              mode="multiple"
              maxTagCount="responsive"
              showSearch
              optionFilterProp="label"
              placeholder="选择实例库"
              options={[{ value: '*', label: '全部（*）' }, ...instanceOptions]}
              onChange={handleScopeChange}
              popupRender={(menu) => (
                <>
                  {menu}
                  <div style={{ display: 'flex', gap: 8, padding: '6px 8px', borderTop: '1px solid #f0f0f0' }}>
                    <Button size="small" type="link" onMouseDown={(e) => e.preventDefault()}
                      onClick={() => policyForm.setFieldValue('scopeId', ['*'])}>全选</Button>
                    <Button size="small" type="link" onMouseDown={(e) => e.preventDefault()}
                      onClick={() => policyForm.setFieldValue('scopeId', [])}>全不选</Button>
                  </div>
                </>
              )}
            />
          </Form.Item>
          <Form.Item name="resourcePattern" label="资源匹配（本体类/属性 IRI，可多选，*=全部实例库）">
            {resourceProps.length > 0 ? (
              <TreeSelect
                treeCheckable
                treeCheckStrictly
                showCheckedStrategy={TreeSelect.SHOW_ALL}
                treeData={resourceTreeData}
                placeholder="选择 IRI（可多选）"
                maxTagCount="responsive"
                treeDefaultExpandAll
                showSearch
                treeNodeFilterProp="title"
                allowClear
                listHeight={480}
              />
            ) : (
              <Input placeholder="http://ontomind.com/ontology/line#Student" />
            )}
          </Form.Item>
        </Form>
      </Modal>

      {/* 数据库数据策略 Modal（关系型数据源表/列级） */}
      <Modal title={editingDbPolicy ? '编辑数据库数据策略' : '新增数据库数据策略'} open={dbPolicyModal} onOk={handleDbPolicyOk} onCancel={() => { setDbPolicyModal(false); setEditingDbPolicy(null); setDbResourceProps([]); }} destroyOnClose>
        <Form form={dbPolicyForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="策略名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：隐藏用户邮箱字段 / 仅开放订单表" maxLength={100} />
          </Form.Item>
          <Form.Item name="effect" label="策略语义" initialValue="DENY" rules={[{ required: true, message: '请选择语义' }]}>
            <Select
              options={[
                { value: 'DENY', label: '拒绝（勾选的表/列将被隐藏）' },
                { value: 'ALLOW', label: '允许（仅勾选的表/列可见）' },
              ]}
              placeholder="选择语义"
            />
          </Form.Item>
          <Form.Item name="scopeId" label="数据源（可多选，*=全部数据源）">
            <Select
              mode="multiple"
              maxTagCount="responsive"
              showSearch
              optionFilterProp="label"
              placeholder="选择数据源"
              options={[{ value: '*', label: '全部（*）' }, ...dataSources.map((d) => ({ value: d.id, label: d.name }))]}
              onChange={handleDbScopeChange}
            />
          </Form.Item>
          <Form.Item name="resourcePattern" label="资源匹配（表/列，可多选，*=全部）">
            {dbResourceProps.length > 0 ? (
              <TreeSelect
                treeCheckable
                treeCheckStrictly
                showCheckedStrategy={TreeSelect.SHOW_ALL}
                treeData={dbResourceTreeData}
                placeholder="选择表/列（可多选）"
                maxTagCount="responsive"
                treeDefaultExpandAll
                showSearch
                treeNodeFilterProp="title"
                allowClear
                listHeight={480}
              />
            ) : (
              <Input placeholder="先选择数据源后展示表/列" />
            )}
          </Form.Item>
        </Form>
      </Modal>

      {/* 外部 MCP 服务数据策略 Modal（服务/工具级） */}
      <Modal title={editingMcpPolicy ? '编辑外部 MCP 策略' : '新增外部 MCP 策略'} open={mcpPolicyModal} onOk={handleMcpPolicyOk} onCancel={() => { setMcpPolicyModal(false); setEditingMcpPolicy(null); setMcpTools([]); }} destroyOnClose>
        <Form form={mcpPolicyForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="策略名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：禁用数据源直连查库工具" maxLength={100} />
          </Form.Item>
          <Form.Item name="effect" label="策略语义" initialValue="DENY" rules={[{ required: true, message: '请选择语义' }]}>
            <Select
              options={[
                { value: 'DENY', label: '拒绝（勾选的服务/工具将被隐藏）' },
                { value: 'ALLOW', label: '允许（仅勾选的服务/工具可见）' },
              ]}
              placeholder="选择语义"
            />
          </Form.Item>
          <Form.Item name="scopeId" label="外部 MCP 服务（可多选，*=全部服务）">
            <Select
              mode="multiple"
              maxTagCount="responsive"
              showSearch
              optionFilterProp="label"
              placeholder="选择外部 MCP 服务"
              options={[{ value: '*', label: '全部（*）' }, ...mcpServers.map((s) => ({ value: s.id, label: s.name }))]}
              onChange={handleMcpScopeChange}
            />
          </Form.Item>
          <Form.Item name="resourcePattern" label="工具（可多选，*=该服务全部工具）">
            <Select
              mode="multiple"
              maxTagCount="responsive"
              showSearch
              optionFilterProp="label"
              placeholder={mcpTools.length > 0 ? '选择工具' : '先选择服务后展示工具'}
              options={[{ value: '*', label: '全部工具（*）' }, ...mcpTools.map((t) => ({ value: t, label: t }))]}
            />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default IamManagement;
