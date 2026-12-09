import { Link } from "react-router";
import { Compass } from "lucide-react";

export default function NotFound() {
  return (
    <main className="fm-state-page">
      <section className="fm-state-card" role="status">
        <span className="fm-state-card__icon" aria-hidden="true">
          <Compass size={22} strokeWidth={1.8} />
        </span>
        <h1>页面不存在！</h1>
        <p>未能找到对应的业务视图，你可以返回 Agent 工作台继续查看果园数据与农事任务。</p>
        <Link to="/workspace" className="fm-state-card__btn">
          返回 Agent 工作台
        </Link>
      </section>
    </main>
  );
}
