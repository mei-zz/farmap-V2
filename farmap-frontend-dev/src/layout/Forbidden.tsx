import { Link } from "react-router";
import { ShieldAlert } from "lucide-react";

export default function Forbidden() {
  return (
    <main className="fm-state-page">
      <section className="fm-state-card" role="alert">
        <span className="fm-state-card__icon" aria-hidden="true">
          <ShieldAlert size={22} strokeWidth={1.8} />
        </span>
        <h1>没有访问权限！</h1>
        <p>当前账号角色不具备访问该治理模块的权限，如需协助请联系农场系统管理员。</p>
        <Link to="/workspace" className="fm-state-card__btn">
          返回 Agent 工作台
        </Link>
      </section>
    </main>
  );
}
