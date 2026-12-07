import React from 'react';
import { logout } from '../api/client';
import { Btn } from '../components/Primitives';

export const NotAdminPage: React.FC = () => (
  <div className="page">
    <div className="no-access">
      <h1 className="page-title">没有控制台管理权限</h1>
      <p>当前账号不具备控制台管理员权限。</p>
      <Btn kind="primary" onClick={() => void logout()}>
        换个账号登录
      </Btn>
    </div>
  </div>
);
