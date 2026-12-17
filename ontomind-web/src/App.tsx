import { Routes, Route, Navigate } from 'react-router-dom';
import MainLayout from './layouts/MainLayout';
import Login from './pages/Login';
import Register from './pages/Register';
import Dashboard from './pages/Dashboard';
import DataSource from './pages/DataSource';
import UnstructuredData from './pages/UnstructuredData';
import Ontology from './pages/Ontology';
import OntologyManager from './pages/OntologyManager';
import ModelManagement from './pages/ModelManagement';
// 以下两项功能暂不对外开放，后续可能清理代码；如项目有相关需求，请在社区提 Issue 反馈诉求。
// import OntologyApiService from './pages/OntologyApp/OntologyApiService';
// import OntologyKnowledgeService from './pages/OntologyApp/OntologyKnowledgeService';
import OntologyAgent from './pages/OntologyAgent';
import InstantiationPipeline from './pages/Instantiation/Pipeline';
import TenantInstanceManagement from './pages/Instantiation/TenantInstanceManagement';
import ShaclConstraintCheck from './pages/Instantiation/Shacl';
import DataBrowser from './pages/DataBrowser';
import UserManagement from './pages/System/UserManagement';
import IamManagement from './pages/System/IamManagement';
import BackupManagement from './pages/System/Backup';
import McpServiceManagement from './pages/System/McpServiceManagement';
import A2aServiceManagement from './pages/System/A2aServiceManagement';
import SystemConfigParams from './pages/System/SystemConfigParams';
import HaManagement from './pages/System/HaManagement';
// import MultiModalKnowledgeService from './pages/OntologyApp/MultiModalKnowledgeService'; // 多模知识服务暂不对外开放
// 多模知识服务已下线，三方知识库集成暂不对外开放，后续可能清理代码。
// import KnowledgeBaseManagement from './pages/KnowledgeBaseManagement';
import MdpCatalog from './pages/MultimodalDataProcessing/MdpCatalog';
import MetadataWorkbench from './pages/MetadataWorkbench';
import TableRelationshipWorkbench from './pages/TableRelationshipWorkbench';
import MdpNotebook from './pages/MultimodalDataProcessing/MdpNotebook';
import MdpJobs from './pages/MultimodalDataProcessing/MdpJobs';
import ActionManagement from './pages/ActionManagement';
import SopEditor from './pages/ActionManagement/SopEditor';
import DecisionAudit from './pages/DecisionAudit';
import OntomindDots from './pages/OntomindDots';
import AuthGuard from './components/AuthGuard';
import AdminGuard from './components/AdminGuard';

// Workshop 应用构建
import WorkshopList from '@workshop/pages/WorkshopList';
import WorkshopEditor from '@workshop/pages/WorkshopEditor';
import WorkshopPreview from '@workshop/pages/WorkshopPreview';
import WorkshopRuntime from '@workshop/pages/WorkshopRuntime';
import WorkshopPublish from '@workshop/pages/WorkshopPublish';
import WorkshopSwrlRules from '@workshop/pages/WorkshopSwrlRules';

function App() {
  return (
    <Routes>
      <Route path="/login" element={<Login />} />
      <Route path="/register" element={<Register />} />
      <Route
        path="/"
        element={
          <AuthGuard>
            <MainLayout />
          </AuthGuard>
        }
      >
        <Route index element={<Navigate to="/dashboard" replace />} />
        <Route path="dashboard" element={<Dashboard />} />
        <Route path="ontomind-dots" element={<OntomindDots />} />
        <Route path="datasource" element={<DataSource />} />
        <Route path="unstructured-data" element={<UnstructuredData />} />
        {/* 多模知识服务已下线，三方知识库集成暂不对外开放，后续可能清理代码。 */}
        {/* <Route path="knowledge-base" element={<KnowledgeBaseManagement />} /> */}
        <Route path="metadata" element={<MetadataWorkbench />} />
        <Route path="mdp/catalog" element={<MdpCatalog />} />
        <Route path="mdp/table-relationships/:domainId?" element={<TableRelationshipWorkbench />} />
        <Route path="mdp/notebook" element={<MdpNotebook />} />
        <Route path="mdp/notebook/:id" element={<MdpNotebook />} />
        <Route path="mdp/jobs" element={<MdpJobs />} />
        <Route path="ontology" element={<Ontology />} />
        <Route path="ontology-manager/*" element={<OntologyManager />} />
        <Route path="action-management" element={<ActionManagement />} />
        <Route path="action-management/:id" element={<SopEditor />} />
        <Route path="decision-audit" element={<DecisionAudit />} />
        <Route path="model-management" element={<AdminGuard><ModelManagement /></AdminGuard>} />
        <Route path="instantiation/pipeline" element={<InstantiationPipeline />} />
        <Route path="instantiation/tenant-instances" element={<TenantInstanceManagement />} />
        <Route path="instantiation/data-browser" element={<DataBrowser />} />
        <Route path="instantiation/shacl" element={<ShaclConstraintCheck />} />
        {/* 以下三项功能暂不对外开放，后续可能清理代码；如项目有相关需求，请在社区提 Issue 反馈诉求。 */}
        {/* <Route path="ontology-app/api-service" element={<OntologyApiService />} /> */}
        {/* <Route path="ontology-app/knowledge-service" element={<OntologyKnowledgeService />} /> */}
        <Route path="ontology-agent" element={<OntologyAgent />} />
        {/* <Route path="ontology-app/multi-modal-knowledge" element={<MultiModalKnowledgeService />} /> */}

        {/* Workshop 本体应用构建 */}
        <Route path="workshop" element={<WorkshopList />} />
        <Route path="workshop/app/:appId" element={<WorkshopEditor />} />
        <Route path="workshop/app/:appId/preview" element={<WorkshopPreview />} />
        <Route path="workshop/app/:appId/publish" element={<WorkshopPublish />} />
        <Route path="workshop/app/:appId/swrl" element={<WorkshopSwrlRules />} />

        <Route path="system/users" element={<AdminGuard><UserManagement /></AdminGuard>} />
        <Route path="system/iam" element={<AdminGuard><IamManagement /></AdminGuard>} />
        <Route path="system/backup" element={<AdminGuard><BackupManagement /></AdminGuard>} />
        <Route path="system/mcp-services" element={<AdminGuard><McpServiceManagement /></AdminGuard>} />
        <Route path="system/config-params" element={<AdminGuard><SystemConfigParams /></AdminGuard>} />
        <Route path="system/a2a-service" element={<AdminGuard><A2aServiceManagement /></AdminGuard>} />
        <Route path="system/ha" element={<AdminGuard><HaManagement /></AdminGuard>} />
      </Route>
      {/* Workshop Runtime：发布后公开访问 */}
      <Route path="workshop/run/:appSlug/:version?" element={<WorkshopRuntime />} />
    </Routes>
  );
}

export default App;
