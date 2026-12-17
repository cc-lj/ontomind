import { Routes, Route, Navigate } from 'react-router-dom';
import WorkshopEditor from './pages/WorkshopEditor';
import WorkshopPreview from './pages/WorkshopPreview';
import WorkshopRuntime from './pages/WorkshopRuntime';
import WorkshopList from './pages/WorkshopList';
import AuthGuard from './components/AuthGuard';

function App() {
  return (
    <Routes>
      <Route path="/" element={<AuthGuard />}>
        <Route index element={<WorkshopList />} />
        <Route path="app/:appId" element={<WorkshopEditor />} />
        <Route path="app/:appId/preview" element={<WorkshopPreview />} />
      </Route>
      <Route path="/run/:appSlug" element={<WorkshopRuntime />} />
    </Routes>
  );
}

export default App;
