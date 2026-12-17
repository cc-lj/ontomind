import { useEffect, useState } from 'react';
import { Outlet } from 'react-router-dom';
import { Spin } from 'antd';
import { isAuthenticated } from '@workshop/utils/auth';

const AuthGuard: React.FC = () => {
  const [checking, setChecking] = useState(true);

  useEffect(() => {
    if (!isAuthenticated()) {
      window.location.href = '/ontomind/login';
    } else {
      setChecking(false);
    }
  }, []);

  if (checking) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}>
        <Spin size="large" tip="验证登录状态..." />
      </div>
    );
  }

  return <Outlet />;
};

export default AuthGuard;
