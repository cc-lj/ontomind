import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Layout, Menu, theme, Tooltip } from 'antd';
import {
  DashboardOutlined,
  RobotOutlined,
  DatabaseOutlined,
  ApartmentOutlined,
  LogoutOutlined,
  FileOutlined,
  SettingFilled,
  ApiOutlined,
  LinkOutlined,
  // MessageOutlined, // 本体知识问答暂不对外开放（如项目需要请在社区提 Issue）
  ThunderboltOutlined,
  SearchOutlined,
  BulbOutlined,
  TeamOutlined,
  ControlOutlined,
  CloudServerOutlined,
  ClusterOutlined,
  // MergeCellsOutlined, // 多模知识服务暂不对外开放（如项目需要请在社区提 Issue）
  AppstoreOutlined,
  // BookOutlined, // 三方知识库集成暂不对外开放（多模知识服务已下线）

  ExperimentOutlined,
  CodeOutlined,
  FolderOutlined,
  ClockCircleOutlined,
  BuildOutlined,
  ToolOutlined,
  AuditOutlined,
  SafetyOutlined,
  SafetyCertificateOutlined,
  SlidersOutlined,
  PlayCircleOutlined,
  SwapOutlined,
} from '@ant-design/icons';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { removeToken, isAdmin } from '@/utils/auth';
import { sendHeartbeat } from '@/api/user';

const { Sider, Content } = Layout;

/**
 * 需要「表头吸附视口」的页面：这些页面的 Content 不能设 overflow:auto。
 * overflow 非 visible 的元素会成为 position:sticky 的滚动容器，而 Content 自身高度随内容、
 * 实际不会滚动（滚的是 window），于是内部 sticky 表头完全失效；对这类页面放开为 visible。
 */
const STICKY_CONTENT_ROUTES = ['/mdp/table-relationships'];

/** 仅在文字被截断时显示 Tooltip 的标签组件 */
const TruncatedLabel: React.FC<{ text: string }> = ({ text }) => {
  const ref = useRef<HTMLSpanElement>(null);
  const [overflow, setOverflow] = useState(false);

  const checkOverflow = useCallback(() => {
    if (ref.current) {
      setOverflow(ref.current.scrollWidth > ref.current.clientWidth);
    }
  }, []);

  useLayoutEffect(() => {
    checkOverflow();
    const el = ref.current;
    if (!el) return;
    // 使用 ResizeObserver 监听宽度变化（侧边栏折叠/展开时）
    const ro = new ResizeObserver(checkOverflow);
    ro.observe(el);
    return () => ro.disconnect();
  }, [checkOverflow]);

  return overflow ? (
    <Tooltip title={text} placement="right">
      <span ref={ref} style={{ display: 'block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{text}</span>
    </Tooltip>
  ) : (
    <span ref={ref} style={{ display: 'block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{text}</span>
  );
};

const wrapLabel = (label: string) => <TruncatedLabel text={label} />;

const getMenuItems = (admin: boolean) => [
  { key: '/dashboard', icon: <DashboardOutlined />, label: wrapLabel('快速指引') },
  { key: '/ontomind-dots', icon: <RobotOutlined />, label: wrapLabel('Ontomind Dots') },
  {
    key: 'data-integration',
    icon: <ClusterOutlined />,
    label: wrapLabel('业务数据集成'),
    children: [
      { key: '/datasource', icon: <DatabaseOutlined />, label: wrapLabel('结构化数据管理') },
      { key: '/unstructured-data', icon: <FileOutlined />, label: wrapLabel('非结构化数据管理') },
      // 多模知识服务已下线，三方知识库集成暂不对外开放，后续可能清理代码。
      // { key: '/knowledge-base', icon: <BookOutlined />, label: wrapLabel('三方知识库集成') },
    ],
  },
  {
    key: 'mdp',
    icon: <ExperimentOutlined />,
    label: wrapLabel('多模数据处理'),
    children: [
      { key: '/metadata', icon: <FolderOutlined />, label: wrapLabel('元数据管理') },
      { key: '/mdp/table-relationships', icon: <ApartmentOutlined />, label: wrapLabel('多表关系发现') },
      { key: '/mdp/notebook', icon: <CodeOutlined />, label: wrapLabel('Notebook AI') },
      { key: '/mdp/jobs', icon: <ClockCircleOutlined />, label: wrapLabel('多模计算任务') },
    ],
  },
  { key: '/ontology', icon: <ApartmentOutlined />, label: wrapLabel('本体自动构建') },
  { key: '/ontology-manager', icon: <ControlOutlined />, label: wrapLabel('本体模型管理') },
  {
    key: 'ontology-instantiation',
    icon: <ThunderboltOutlined />,
    label: wrapLabel('本体实例化'),
    children: [
      { key: '/instantiation/tenant-instances', icon: <SettingFilled />, label: wrapLabel('租户与实例管理') },
      { key: '/instantiation/pipeline', icon: <ApartmentOutlined />, label: wrapLabel('实例化流水线作业管理') },
      { key: '/instantiation/data-browser', icon: <SearchOutlined />, label: wrapLabel('本体知识库管理') },
      { key: '/instantiation/shacl', icon: <SafetyOutlined />, label: wrapLabel('SHACL约束校验') },
    ],
  },
  { key: '/action-management', icon: <PlayCircleOutlined />, label: wrapLabel('本体Action管理') },
  {
    key: 'ontology-app-service',
    icon: <AppstoreOutlined />,
    label: wrapLabel('本体应用服务'),
    children: [
      // 以下三项功能暂不对外开放，后续可能清理代码；如项目有相关需求，请在社区提 Issue 反馈诉求。
      // { key: '/ontology-app/api-service', icon: <ApiOutlined />, label: wrapLabel('本体API应用') },
      // { key: '/ontology-app/knowledge-service', icon: <MessageOutlined />, label: wrapLabel('本体知识问答') },
      { key: '/ontology-agent', icon: <BulbOutlined />, label: wrapLabel('本体智能体') },
      // { key: '/ontology-app/multi-modal-knowledge', icon: <MergeCellsOutlined />, label: wrapLabel('多模知识服务') },
    ],
  },
  {
    key: 'ontology-app-builder',
    icon: <BuildOutlined />,
    label: wrapLabel('本体应用构建'),
    children: [
      { key: '/workshop', icon: <ToolOutlined />, label: wrapLabel('Workshop') },
    ],
  },
  { key: '/decision-audit', icon: <AuditOutlined />, label: wrapLabel('决策审计') },
  {
    key: 'system-management',
    icon: <ControlOutlined />,
    label: wrapLabel('系统管理'),
    children: [
      ...(admin ? [
        { key: '/model-management', icon: <SettingFilled />, label: wrapLabel('模型管理') },
        { key: '/system/users', icon: <TeamOutlined />, label: wrapLabel('用户管理') },
        { key: '/system/iam', icon: <SafetyCertificateOutlined />, label: wrapLabel('权限管理') },
        { key: '/system/backup', icon: <CloudServerOutlined />, label: wrapLabel('备份恢复管理') },
        { key: '/system/mcp-services', icon: <ApiOutlined />, label: wrapLabel('MCP服务') },
        { key: '/system/a2a-service', icon: <LinkOutlined />, label: wrapLabel('A2A服务') },
        { key: '/system/config-params', icon: <SlidersOutlined />, label: wrapLabel('系统配置参数') },
        { key: '/system/ha', icon: <SwapOutlined />, label: wrapLabel('主备管理') },
      ] : []),
      { key: 'logout', icon: <LogoutOutlined />, label: wrapLabel('退出登录') },
    ],
  },
];

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(false);
  const [openKeys, setOpenKeys] = useState<string[]>([]);
  const location = useLocation();
  const navigate = useNavigate();
  const admin = isAdmin();
  const stickyContentPage = STICKY_CONTENT_ROUTES.some(p => location.pathname.startsWith(p));
  const {
    token: { colorBgContainer, borderRadiusLG },
  } = theme.useToken();

  const handleLogout = () => {
    removeToken();
    navigate('/login');
  };

  // 根据当前路径计算应展开的父级菜单
  const pathToParent: Record<string, string> = {
    '/datasource': 'data-integration',
    '/unstructured-data': 'data-integration',
    // 多模知识服务已下线，三方知识库集成暂不对外开放。
    // '/knowledge-base': 'data-integration',
    '/metadata': 'mdp',
    '/mdp/table-relationships': 'mdp',
    '/mdp/notebook': 'mdp',
    '/mdp/jobs': 'mdp',
    '/instantiation/tenant-instances': 'ontology-instantiation',
    '/instantiation/pipeline': 'ontology-instantiation',
    '/instantiation/data-browser': 'ontology-instantiation',
    '/instantiation/shacl': 'ontology-instantiation',
    // 以下三条路径对应暂不对外开放的功能，同步隐藏（如项目需要请在社区提 Issue 反馈诉求）。
    // '/ontology-app/api-service': 'ontology-app-service',
    // '/ontology-app/knowledge-service': 'ontology-app-service',
    '/ontology-agent': 'ontology-app-service',
    // '/ontology-app/multi-modal-knowledge': 'ontology-app-service',
    '/workshop': 'ontology-app-builder',
    '/model-management': 'system-management',
    '/system/users': 'system-management',
    '/system/backup': 'system-management',
    '/system/mcp-services': 'system-management',
    '/system/a2a-service': 'system-management',
    '/system/config-params': 'system-management',
    '/system/ha': 'system-management',
  };
  const activeOpenKey = pathToParent[location.pathname] || '';

  // 全局心跳定时器：每2分钟上报一次，保持用户在线状态
  useEffect(() => {
    sendHeartbeat().catch(() => {});
    const interval = setInterval(() => {
      sendHeartbeat().catch(() => {});
    }, 120000);
    return () => clearInterval(interval);
  }, []);

  // 路由变化时自动展开对应的父级菜单
  useEffect(() => {
    if (activeOpenKey) {
      setOpenKeys(prev => {
        if (!prev.includes(activeOpenKey)) {
          return [...prev, activeOpenKey];
        }
        return prev;
      });
    }
  }, [activeOpenKey]);

  const menuItems = getMenuItems(admin);

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <style>{`
        /* 一级：菜单项和子菜单标题统一样式 */
        .ant-menu-dark.ant-menu-inline .ant-menu-item,
        .ant-menu-dark.ant-menu-inline .ant-menu-submenu-title {
          margin-top: 0 !important;
          margin-bottom: 0 !important;
          padding: 0 20px !important;
          line-height: 38px !important;
          height: 38px !important;
        }
        /* 一级底色略浅，与二级区分 */
        .ant-menu-dark.ant-menu-inline > .ant-menu-item,
        .ant-menu-dark.ant-menu-inline > .ant-menu-submenu > .ant-menu-submenu-title {
          background: rgba(255,255,255,0.06) !important;
        }
        /* 二级菜单：缩进、小字体、紧凑 */
        .ant-menu-dark.ant-menu-inline .ant-menu-sub .ant-menu-item {
          font-size: 11px !important;
          line-height: 30px !important;
          height: 30px !important;
          padding-left: 30px !important;
        }
      `}</style>
      <Sider collapsible collapsed={collapsed} onCollapse={setCollapsed}>
        <div style={{ height: 64, display: 'flex', alignItems: 'center', justifyContent: 'center', borderBottom: '1px solid rgba(255,255,255,0.1)' }}>
          <span style={{ color: '#fff', fontSize: collapsed ? 14 : 18, fontWeight: 700, whiteSpace: 'nowrap' }}>
            {collapsed ? 'OM' : 'OntoMind'}
          </span>
        </div>
        <Menu
          theme="dark"
          mode="inline"
          selectedKeys={[location.pathname]}
          openKeys={openKeys}
          onOpenChange={setOpenKeys}
          items={menuItems}
          onClick={({ key }) => {
            if (key === 'logout') {
              handleLogout();
            } else {
              navigate(key);
            }
          }}
          style={{ borderInlineEnd: 0, fontSize: 13 }}
        />
      </Sider>
      <Layout>
        <Content style={{ margin: 24, padding: 24, background: colorBgContainer, borderRadius: borderRadiusLG, overflow: stickyContentPage ? 'visible' : 'auto', minHeight: 280 }}>
          <Outlet />
        </Content>
      </Layout>
    </Layout>
  );
};

export default MainLayout;
