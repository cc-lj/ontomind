import React, { useState, useEffect, useCallback, useRef } from 'react';
import {
  Table, Button, Input, Space, Modal, Form, Select, Tag, message, Popconfirm, Tooltip, Typography,
  Card, Statistic, Row, Col, Badge,
} from 'antd';
import {
  PlusOutlined, SearchOutlined, ReloadOutlined, KeyOutlined, DeleteOutlined,
  TeamOutlined, CheckCircleOutlined, MinusCircleOutlined,
} from '@ant-design/icons';
import { getUsers, createUser, updateUser, deleteUser, resetPassword, batchDeleteUsers, getUserStats } from '@/api/user';
import type { User, CreateUserRequest, UpdateUserRequest, UserStats } from '@/types';
import { listRoles, listGroups } from '@/api/iam';
import type { IamRole, IamGroup } from '@/api/iam';

const ROLE_OPTIONS = [
  { value: 'admin', label: '管理员' },
  { value: 'operator', label: '操作员' },
  { value: 'viewer', label: '只读查看者' },
];

const STATUS_MAP: Record<string, { color: string; text: string }> = {
  active: { color: 'green', text: '正常' },
  disabled: { color: 'red', text: '禁用' },
};

const UserManagement: React.FC = () => {
  const [users, setUsers] = useState<User[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [keyword, setKeyword] = useState('');
  const [onlineFilter, setOnlineFilter] = useState<boolean | undefined>(undefined);
  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [modalVisible, setModalVisible] = useState(false);
  const [editingUser, setEditingUser] = useState<User | null>(null);
  const [resetPwdVisible, setResetPwdVisible] = useState(false);
  const [resetPwdUser, setResetPwdUser] = useState<User | null>(null);
  const [stats, setStats] = useState<UserStats>({ total: 0, online: 0, offline: 0 });
  const [iamRoles, setIamRoles] = useState<IamRole[]>([]);
  const [groups, setGroups] = useState<IamGroup[]>([]);
  const [form] = Form.useForm();
  const [resetPwdForm] = Form.useForm();

  const pageSizeRef = useRef(pagination.pageSize);
  const searchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const fetchStats = useCallback(async () => {
    try {
      const result = await getUserStats();
      setStats(result);
    } catch {
      // 错误已在拦截器中处理
    }
  }, []);

  const fetchData = useCallback(async (page: number, size: number, kw?: string, online?: boolean) => {
    setLoading(true);
    try {
      const result = await getUsers({
        keyword: kw || undefined,
        online: online,
        page: page,
        size,
        sortBy: 'createdAt',
        sortDir: 'desc',
      });
      setUsers(result.content);
      setPagination({ current: result.number + 1, pageSize: result.size, total: result.totalElements });
    } catch {
      // 错误已在拦截器中处理
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    fetchData(0, pageSizeRef.current);
    fetchStats();
  }, [fetchData, fetchStats]);

  // 加载 IAM 数据（数据角色 / 组织 / 组），供用户表单选择
  useEffect(() => {
    (async () => {
      try {
        const [r, g] = await Promise.all([listRoles(), listGroups()]);
        setIamRoles(r || []); setGroups(g || []);
      } catch { /* handled */ }
    })();
  }, []);

  // 定时刷新统计数据（每30秒），保持在线用户数实时更新
  useEffect(() => {
    const interval = setInterval(() => {
      fetchStats();
    }, 30000);
    return () => clearInterval(interval);
  }, [fetchStats]);

  // 防抖搜索：输入后 300ms 自动搜索
  const handleKeywordChange = useCallback((value: string) => {
    setKeyword(value);
    if (searchTimerRef.current) {
      clearTimeout(searchTimerRef.current);
    }
    searchTimerRef.current = setTimeout(() => {
      setPagination((prev) => ({ ...prev, current: 1 }));
      fetchData(0, pageSizeRef.current, value, onlineFilter);
    }, 300);
  }, [onlineFilter, fetchData]);

  // 清理定时器
  useEffect(() => {
    return () => {
      if (searchTimerRef.current) {
        clearTimeout(searchTimerRef.current);
      }
    };
  }, []);

  const handleSearch = () => {
    if (searchTimerRef.current) {
      clearTimeout(searchTimerRef.current);
    }
    setPagination((prev) => ({ ...prev, current: 1 }));
    fetchData(0, pagination.pageSize, keyword, onlineFilter);
  };

  const handleTableChange = (pag: any, _filters: any, _sorter: any, extra: any) => {
    // 取消防抖定时器，避免覆盖过滤/分页操作
    if (searchTimerRef.current) {
      clearTimeout(searchTimerRef.current);
    }
    // 处理在线状态过滤
    if (extra.action === 'filter') {
      const filteredValues = _filters?.online;
      const newOnlineFilter = filteredValues && filteredValues.length > 0 ? filteredValues[0] as boolean : undefined;
      setOnlineFilter(newOnlineFilter);
      setPagination((prev) => ({ ...prev, current: 1 }));
      fetchData(0, pageSizeRef.current, keyword, newOnlineFilter);
    } else {
      fetchData(pag.current - 1, pag.pageSize, keyword, onlineFilter);
    }
  };

  const handleAdd = () => {
    setEditingUser(null);
    form.resetFields();
    setModalVisible(true);
  };

  const handleEdit = (record: User) => {
    setEditingUser(record);
    // 先清空上次残留（如新建时的 password），再回显当前行，避免跨行串值
    form.resetFields();
    form.setFieldsValue({
      username: record.username,
      email: record.email,
      role: record.role,
      groupIds: record.groupIds || [],
      status: record.status,
    });
    setModalVisible(true);
  };

  const handleModalOk = async () => {
    try {
      const values = await form.validateFields();
      if (editingUser) {
        const updateData: UpdateUserRequest = {
          email: values.email,
          role: values.role,
          status: values.status,
          // 空数组=清空全部组（数据角色随之清空）
          groupIds: values.groupIds ?? [],
        };
        await updateUser(editingUser.id, updateData);
        message.success('用户更新成功');
      } else {
        const createData: CreateUserRequest = {
          username: values.username,
          password: values.password,
          email: values.email,
          role: values.role,
          groupIds: values.groupIds ?? [],
        };
        await createUser(createData);
        message.success('用户创建成功');
      }
      setModalVisible(false);
      fetchData(0, pagination.pageSize, keyword, onlineFilter);
      fetchStats();
    } catch {
      // 表单验证失败
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteUser(id);
      message.success('用户删除成功');
      fetchData(pagination.current - 1, pagination.pageSize, keyword, onlineFilter);
      fetchStats();
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleBatchDelete = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 个用户吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteUsers(selectedRowKeys as string[]);
          message.success(`成功删除 ${selectedRowKeys.length} 个用户`);
          setSelectedRowKeys([]);
          fetchData(0, pagination.pageSize, keyword, onlineFilter);
          fetchStats();
        } catch {
          // 错误已在拦截器中处理
        }
      },
    });
  };

  const handleResetPwd = (record: User) => {
    setResetPwdUser(record);
    resetPwdForm.resetFields();
    setResetPwdVisible(true);
  };

  const handleResetPwdOk = async () => {
    try {
      const values = await resetPwdForm.validateFields();
      await resetPassword(resetPwdUser!.id, values.newPassword);
      message.success('密码重置成功');
      setResetPwdVisible(false);
    } catch {
      // 表单验证失败
    }
  };

  const columns = [
    {
      title: '用户名',
      dataIndex: 'username',
      key: 'username',
      width: 140,
    },
    {
      title: '邮箱',
      dataIndex: 'email',
      key: 'email',
      width: 200,
      render: (v: string) => v || '-',
    },
    {
      title: '平台角色',
      dataIndex: 'role',
      key: 'role',
      width: 120,
      render: (v: string) => {
        const option = ROLE_OPTIONS.find((o) => o.value === v);
        return option?.label || v;
      },
    },
    {
      title: '组',
      dataIndex: 'groupIds',
      key: 'groupIds',
      width: 160,
      ellipsis: true,
      render: (v: string[]) => {
        if (!v || v.length === 0) return '-';
        const names = v.map((gid) => groups.find((g) => g.id === gid)?.name || gid);
        return <Tooltip title={names.join('、')}>{names.join('、')}</Tooltip>;
      },
    },
    {
      title: '数据角色',
      dataIndex: 'dataRoleIds',
      key: 'dataRoleIds',
      width: 360,
      ellipsis: true,
      render: (v: string[]) => {
        if (!v || v.length === 0) return '-';
        const names = v.map((id) => iamRoles.find((r) => r.id === id)?.name || id);
        return <Tooltip title={names.join('、')}>{names.join('、')}</Tooltip>;
      },
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 80,
      render: (v: string) => {
        const s = STATUS_MAP[v] || { color: 'default', text: v };
        return <Tag color={s.color}>{s.text}</Tag>;
      },
    },
    {
      title: '在线状态',
      dataIndex: 'online',
      key: 'online',
      width: 100,
      filters: [
        { text: '在线', value: true },
        { text: '离线', value: false },
      ],
      filteredValue: onlineFilter !== undefined ? [onlineFilter] : undefined,
      onFilter: (value: any) => {
        // 服务端过滤，通过 handleTableChange 中的回调实现
        return true;
      },
      filterMultiple: false,
      render: (v: boolean) => (
        v ? (
          <span><Badge status="success" /> 在线</span>
        ) : (
          <span><Badge status="default" /> 离线</span>
        )
      ),
    },
    {
      title: '最近登录时间',
      dataIndex: 'lastLoginAt',
      key: 'lastLoginAt',
      width: 180,
      render: (v: string) => (v ? new Date(v).toLocaleString() : '-'),
    },
    {
      title: '创建时间',
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 180,
      render: (v: string) => (v ? new Date(v).toLocaleString() : '-'),
    },
    {
      title: '操作',
      key: 'action',
      width: 220,
      render: (_: any, record: User) => (
        <Space size="small">
          <Tooltip title="编辑">
            <Button type="link" size="small" onClick={() => handleEdit(record)}>
              编辑
            </Button>
          </Tooltip>
          <Tooltip title="重置密码">
            <Button type="link" size="small" icon={<KeyOutlined />} onClick={() => handleResetPwd(record)}>
              重置密码
            </Button>
          </Tooltip>
          <Popconfirm
            title="确定删除此用户？"
            onConfirm={() => handleDelete(record.id)}
            okText="确定"
            cancelText="取消"
          >
            <Button type="link" size="small" danger>
              删除
            </Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div style={{ padding: '0 0' }}>
      {/* Header */}
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Typography.Title level={4} style={{ margin: 0 }}>用户管理</Typography.Title>
          <Typography.Text type="secondary" style={{ fontSize: 13 }}>管理平台用户账号、角色与权限</Typography.Text>
        </div>
      </div>

      {/* 统计卡片 */}
      <Row gutter={16} style={{ marginBottom: 16 }}>
        <Col span={8}>
          <Card>
            <Statistic
              title="总用户数"
              value={stats.total}
              prefix={<TeamOutlined style={{ color: '#1677ff' }} />}
              valueStyle={{ color: '#1677ff' }}
            />
          </Card>
        </Col>
        <Col span={8}>
          <Card>
            <Statistic
              title="在线用户数"
              value={stats.online}
              prefix={<CheckCircleOutlined style={{ color: '#52c41a' }} />}
              valueStyle={{ color: '#52c41a' }}
            />
          </Card>
        </Col>
        <Col span={8}>
          <Card>
            <Statistic
              title="离线用户数"
              value={stats.offline}
              prefix={<MinusCircleOutlined style={{ color: '#999' }} />}
              valueStyle={{ color: '#999' }}
            />
          </Card>
        </Col>
      </Row>

      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between' }}>
        <Space>
          <Input
            placeholder="搜索用户名/邮箱（自动搜索）"
            value={keyword}
            onChange={(e) => handleKeywordChange(e.target.value)}
            onPressEnter={handleSearch}
            style={{ width: 260 }}
            prefix={<SearchOutlined />}
            allowClear
            onClear={() => {
              if (searchTimerRef.current) clearTimeout(searchTimerRef.current);
              setKeyword('');
              setPagination((prev) => ({ ...prev, current: 1 }));
              fetchData(0, pagination.pageSize, '', onlineFilter);
            }}
          />
          <Button icon={<ReloadOutlined />} onClick={() => { setKeyword(''); setOnlineFilter(undefined); setPagination((p) => ({ ...p, current: 1 })); fetchData(0, pagination.pageSize, '', undefined); }}>
            重置
          </Button>
        </Space>
        <Button type="primary" icon={<PlusOutlined />} onClick={handleAdd}>
          新增用户
        </Button>
        {selectedRowKeys.length > 0 && (
          <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
            批量删除 ({selectedRowKeys.length})
          </Button>
        )}
      </div>

      <Table
        rowKey="id"
        columns={columns}
        dataSource={users.slice().sort((a, b) => String(a.username || '').localeCompare(String(b.username || '')))}
        loading={loading}
        rowSelection={{
          selectedRowKeys,
          onChange: setSelectedRowKeys,
        }}
        pagination={{
          ...pagination,
          showSizeChanger: true,
          showTotal: (total) => `共 ${total} 条`,
        }}
        onChange={handleTableChange}
      />

      {/* 新增/编辑用户弹窗 */}
      <Modal
        title={editingUser ? '编辑用户' : '新增用户'}
        open={modalVisible}
        onOk={handleModalOk}
        onCancel={() => setModalVisible(false)}
        destroyOnClose
      >
        <Form form={form} layout="vertical" preserve={false}>
          <Form.Item name="username" label="用户名" rules={[{ required: true, message: '请输入用户名' }, { min: 2, max: 50, message: '用户名长度为2-50个字符' }]}>
            <Input disabled={!!editingUser} placeholder="请输入用户名" />
          </Form.Item>
          {!editingUser && (
            <Form.Item name="password" label="密码" rules={[{ required: true, message: '请输入密码' }, { min: 6, message: '密码至少6个字符' }]}>
              <Input.Password placeholder="请输入密码" />
            </Form.Item>
          )}
          <Form.Item name="email" label="邮箱" rules={[{ type: 'email', message: '邮箱格式不正确' }]}>
            <Input placeholder="请输入邮箱" />
          </Form.Item>
          <Form.Item name="role" label="平台角色" rules={[{ required: true, message: '请选择平台角色' }]}>
            <Select options={ROLE_OPTIONS} placeholder="请选择平台角色（管理员/操作员/只读）" />
          </Form.Item>
          <Card size="small" title="数据权限管理" style={{ marginTop: 8 }}>
            <Form.Item name="groupIds" label="组" tooltip="数据角色挂在组上，加入组即继承该组配置的数据角色；可多选，新建留空默认加入「默认组」（读写）">
              <Select mode="multiple" allowClear maxTagCount="responsive" showSearch optionFilterProp="label" placeholder="选择要加入的组（数据角色随组继承）" options={groups.map((g) => ({ value: g.id, label: g.name }))} />
            </Form.Item>
          </Card>
          {editingUser && (
            <Form.Item name="status" label="状态">
              <Select
                options={[
                  { value: 'active', label: '正常' },
                  { value: 'disabled', label: '禁用' },
                ]}
                placeholder="请选择状态"
              />
            </Form.Item>
          )}
        </Form>
      </Modal>

      {/* 重置密码弹窗 */}
      <Modal
        title={`重置密码 - ${resetPwdUser?.username || ''}`}
        open={resetPwdVisible}
        onOk={handleResetPwdOk}
        onCancel={() => setResetPwdVisible(false)}
        destroyOnClose
      >
        <Form form={resetPwdForm} layout="vertical" preserve={false}>
          <Form.Item name="newPassword" label="新密码" rules={[{ required: true, message: '请输入新密码' }, { min: 6, message: '密码至少6个字符' }]}>
            <Input.Password placeholder="请输入新密码" />
          </Form.Item>
          <Form.Item name="confirmPassword" label="确认密码" dependencies={['newPassword']} rules={[
            { required: true, message: '请确认密码' },
            ({ getFieldValue }) => ({
              validator(_, value) {
                if (!value || getFieldValue('newPassword') === value) {
                  return Promise.resolve();
                }
                return Promise.reject(new Error('两次密码不一致'));
              },
            }),
          ]}>
            <Input.Password placeholder="请再次输入新密码" />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default UserManagement;
