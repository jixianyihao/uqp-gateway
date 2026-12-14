import { logout } from '../api/client';
import { Btn } from '../components/Primitives';

export function NotAdminPage() {
  return (
    <main className="no-access-page">
      <div className="no-access-card no-access">
        <h1 className="page-title">没有控制台管理权限</h1>
        <p>请使用平台管理员或租户管理员账号登录。如需管理租户，请联系平台管理员授权。</p>
        <Btn kind="primary" onClick={() => void logout()}>
          换个账号登录
        </Btn>
      </div>
    </main>
  );
}
