import React, { useCallback, useEffect, useState } from 'react';
import { ConfigProvider, Segmented, theme, Button, Avatar } from 'antd';
import { RobotOutlined, ThunderboltOutlined, EditOutlined, MenuUnfoldOutlined, UserOutlined } from '@ant-design/icons';
import { getUsername } from '@/utils/auth';
import ProactiveTab from './ProactiveTab';
import ModelingTab from './ModelingTab';
import DotsChat from './DotsChat';

type DotsTab = 'proactive' | 'modeling';

/** 主动值守主题：与全站一致的亮色（默认）主题，仅保留 Dots 蓝色主色 */
const BIG_THEME = {
  algorithm: theme.defaultAlgorithm,
  token: {
    colorPrimary: '#1677ff',
    colorInfo: '#1677ff',
    colorLink: '#1677ff',
    borderRadius: 6,
  },
};

/** 主动值守样式：白底 + 浅灰描边面板 + 四角括号 + 大数字（与其他页面风格一致） */
const BIG_SCREEN_CSS = `
.ds-screen{
  margin:-24px;
  height:calc(100vh - 96px);
  overflow:hidden;
  padding:20px 24px 24px;
  display:flex;flex-direction:column;gap:16px;
  color:rgba(0,0,0,0.88);
  background:#fff;
}
.ds-header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:12px;
  padding-bottom:14px;border-bottom:1px solid #f0f0f0;}
.ds-header-left{display:flex;align-items:center;gap:14px;}
.ds-logo{display:inline-flex;align-items:center;justify-content:center;width:44px;height:44px;border-radius:10px;
  font-size:22px;color:#fff;background:linear-gradient(135deg,#22d3ee,#1677ff);}
.ds-title{font-size:22px;font-weight:700;letter-spacing:1px;color:rgba(0,0,0,0.88);}
.ds-header-right{display:flex;align-items:center;gap:20px;flex-wrap:wrap;}
.ds-clock{text-align:right;line-height:1.1;}
.ds-clock-time{font-size:24px;font-weight:700;color:#1677ff;font-variant-numeric:tabular-nums;letter-spacing:2px;}
.ds-clock-date{font-size:12px;color:rgba(0,0,0,0.45);margin-top:2px;}

.ds-panel{position:relative;background:#fff;border:1px solid #f0f0f0;border-radius:8px;padding:14px 16px;
  box-shadow:0 1px 2px rgba(0,0,0,0.03);}
.ds-panel-head{display:flex;align-items:center;justify-content:space-between;margin-bottom:12px;}
.ds-panel-title{position:relative;padding-left:12px;font-size:15px;font-weight:600;color:rgba(0,0,0,0.85);}
.ds-panel-title::before{content:"";position:absolute;left:0;top:50%;transform:translateY(-50%);
  width:4px;height:16px;border-radius:2px;background:linear-gradient(180deg,#22d3ee,#1677ff);}
.ds-panel-extra{display:flex;align-items:center;gap:8px;}
.ds-panel-body{color:rgba(0,0,0,0.65);}
.ds-corner{position:absolute;width:12px;height:12px;border:0 solid #1677ff;pointer-events:none;opacity:.55;}
.ds-corner.tl{top:-1px;left:-1px;border-top-width:2px;border-left-width:2px;}
.ds-corner.tr{top:-1px;right:-1px;border-top-width:2px;border-right-width:2px;}
.ds-corner.bl{bottom:-1px;left:-1px;border-bottom-width:2px;border-left-width:2px;}
.ds-corner.br{bottom:-1px;right:-1px;border-bottom-width:2px;border-right-width:2px;}

.ds-kpi{position:relative;background:#fff;border:1px solid #f0f0f0;border-radius:8px;padding:14px 16px;
  display:flex;align-items:center;gap:12px;height:100%;box-shadow:0 1px 2px rgba(0,0,0,0.03);}
.ds-kpi-icon{display:inline-flex;align-items:center;justify-content:center;flex:0 0 auto;width:44px;height:44px;border-radius:10px;
  font-size:20px;color:#1677ff;background:rgba(22,119,255,0.08);border:1px solid rgba(22,119,255,0.18);}
.ds-kpi-main{min-width:0;}
.ds-kpi-value{font-size:26px;font-weight:700;line-height:1.1;color:rgba(0,0,0,0.88);font-variant-numeric:tabular-nums;}
.ds-kpi-suffix{font-size:13px;font-weight:400;color:rgba(0,0,0,0.45);margin-left:4px;}
.ds-kpi-label{font-size:12px;color:rgba(0,0,0,0.45);margin-top:4px;}

.ds-job-grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;text-align:center;}
.ds-job-cell{background:#fafafa;border:1px solid #f0f0f0;border-radius:6px;padding:10px 4px;}
.ds-job-num{font-size:24px;font-weight:700;color:rgba(0,0,0,0.88);font-variant-numeric:tabular-nums;line-height:1.1;}
.ds-job-lbl{font-size:12px;color:rgba(0,0,0,0.45);margin-top:3px;}

.ds-meter{margin-bottom:10px;}
.ds-meter:last-child{margin-bottom:0;}
.ds-meter-head{display:flex;justify-content:space-between;align-items:center;font-size:13px;color:rgba(0,0,0,0.65);margin-bottom:6px;}
.ds-meter-num{font-weight:700;font-variant-numeric:tabular-nums;}
.ds-meter-track{height:10px;border-radius:5px;background:#f0f0f0;overflow:hidden;}
.ds-meter-fill{height:100%;border-radius:5px;transition:width .5s ease;}
.ds-meter-detail{font-size:12px;color:rgba(0,0,0,0.45);margin-top:6px;}

.ds-status{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:10px 16px;border-radius:8px;
  border:1px solid #f0f0f0;background:#fff;}
.ds-status-dot{width:10px;height:10px;border-radius:50%;flex:0 0 auto;}
.ds-status-text{font-size:15px;font-weight:600;color:rgba(0,0,0,0.85);}
.ds-status-sub{font-size:12px;color:rgba(0,0,0,0.45);}
.ds-badge{display:inline-flex;align-items:center;gap:4px;font-size:11px;line-height:1;
  padding:3px 8px;border-radius:10px;border:1px solid;white-space:nowrap;}

.ds-hero{position:relative;display:flex;align-items:center;justify-content:space-between;gap:16px;flex-wrap:wrap;
  padding:14px 18px;border-radius:10px;border:1px solid #e6f4ff;
  background:linear-gradient(135deg,#f0f9ff,#ffffff);}
.ds-hero-left{display:flex;align-items:center;gap:14px;}
.ds-avatar{position:relative;display:inline-flex;align-items:center;justify-content:center;flex:0 0 auto;
  width:52px;height:52px;border-radius:50%;font-size:26px;color:#fff;
  background:linear-gradient(135deg,#22d3ee,#1677ff);}
.ds-avatar::after{content:"";position:absolute;inset:-6px;border-radius:50%;border:1px solid rgba(34,211,238,0.5);
  animation:dsPulse 2s ease-out infinite;}
@keyframes dsPulse{0%{transform:scale(0.9);opacity:.9;}70%{transform:scale(1.25);opacity:0;}100%{transform:scale(1.25);opacity:0;}}
.ds-hero-title{font-size:18px;font-weight:700;color:rgba(0,0,0,0.88);letter-spacing:1px;}
.ds-hero-sub{display:flex;align-items:center;gap:7px;font-size:12px;color:rgba(0,0,0,0.45);margin-top:4px;}
.ds-pulse-dot{width:8px;height:8px;border-radius:50%;background:#52c41a;
  animation:dsBlink 1.6s ease-in-out infinite;}
@keyframes dsBlink{0%,100%{opacity:1;}50%{opacity:.35;}}
.ds-hero-stats{display:flex;align-items:center;gap:10px;flex-wrap:wrap;}
.ds-hero-stat{min-width:76px;text-align:center;padding:8px 12px;border-radius:8px;
  background:#f0f9ff;border:1px solid #e6f4ff;}
.ds-hero-num{font-size:22px;font-weight:700;color:#1677ff;font-variant-numeric:tabular-nums;line-height:1.1;}
.ds-hero-num-link{cursor:pointer;text-decoration:none;}
.ds-hero-num-link:hover{text-decoration:underline;}
.ds-hero-lbl{font-size:11px;color:rgba(0,0,0,0.45);margin-top:3px;}

.ds-activity{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:10px 16px;border-radius:8px;
  background:#fafafa;border:1px solid #f0f0f0;}
.ds-activity-label{font-size:12px;font-weight:600;color:#1677ff;white-space:nowrap;}
.ds-activity-item{display:inline-flex;align-items:center;gap:6px;font-size:12px;color:rgba(0,0,0,0.65);
  padding:3px 10px;border-radius:12px;background:#fff;border:1px solid #f0f0f0;}
.ds-activity-item b{color:rgba(0,0,0,0.88);font-weight:600;}
.ds-activity-dot{width:6px;height:6px;border-radius:50%;flex:0 0 auto;}
.ds-activity-patrol .ds-activity-dot{background:#1677ff;}
.ds-activity-found .ds-activity-dot{background:#ff4d4f;}
.ds-activity-resolved .ds-activity-dot{background:#52c41a;}
.ds-activity-time{color:rgba(0,0,0,0.45);font-variant-numeric:tabular-nums;}

.ds-list{max-height:380px;overflow-y:auto;}
.ds-list::-webkit-scrollbar{width:6px;}
.ds-list::-webkit-scrollbar-thumb{background:rgba(0,0,0,0.15);border-radius:3px;}
.ds-list-item{padding:9px 10px;border-radius:6px;margin-bottom:8px;
  background:#fafafa;border:1px solid #f0f0f0;border-left:3px solid #ff4d4f;}
.ds-list-item:last-child{margin-bottom:0;}
.ds-list-title{display:flex;align-items:center;gap:8px;flex-wrap:wrap;font-size:13px;color:rgba(0,0,0,0.88);}
.ds-list-desc{font-size:12px;color:rgba(0,0,0,0.45);margin-top:3px;word-break:break-all;}
.ds-list-time{font-size:12px;color:rgba(0,0,0,0.35);}
.ds-monospace{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:12px;white-space:pre-wrap;word-break:break-all;}
.ds-subhead{font-size:13px;color:rgba(0,0,0,0.85);font-weight:600;margin:2px 0 8px;}
.ds-footer{font-size:12px;color:rgba(0,0,0,0.35);text-align:center;padding-top:4px;}

.ds-user{display:inline-flex;align-items:center;gap:10px;padding:8px 16px;border-radius:12px;
  background:#fff;border:1px solid #f0f0f0;font-size:22px;color:rgba(0,0,0,0.88);}
.ds-user .ant-avatar{flex:0 0 auto;}
.ds-user-name{font-weight:700;letter-spacing:1px;max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}

.ds-screen .ant-segmented{background:#f0f0f0;border:1px solid #e5e7eb;}
.ds-screen .ant-segmented-item-selected .ant-segmented-item-label{color:#1677ff;font-weight:600;}
.ds-screen .ant-empty-description{color:rgba(0,0,0,0.45);}
.ds-screen .ant-btn-link{color:#1677ff;}

.ds-topnav{display:flex;justify-content:center;}
.ds-topnav .ant-segmented{background:#e6f4ff;border:1px solid #bae0ff;padding:4px;border-radius:10px;}
.ds-topnav .ant-segmented .ant-segmented-item-label{font-weight:600;}
.ds-topnav .ant-segmented-item-selected .ant-segmented-item-label{color:rgba(0,0,0,0.85) !important;font-weight:700;}

.ds-proactive-body{display:flex;gap:16px;flex:1;min-height:0;}
.ds-chat-col{position:relative;flex:0 0 420px;min-width:0;min-height:0;display:flex;flex-direction:column;
  border-radius:8px;border:1px solid #f0f0f0;background:#fff;overflow:hidden;box-shadow:0 1px 2px rgba(0,0,0,0.03);
  transition:flex-basis .2s ease;}
.ds-chat-col.collapsed{flex:0 0 44px;}
.ds-chat-col.full{flex:1 1 100%;}
.ds-main-col{flex:1;min-width:0;min-height:0;overflow-y:auto;padding-right:2px;}
.ds-main-col::-webkit-scrollbar{width:6px;}
.ds-main-col::-webkit-scrollbar-thumb{background:rgba(0,0,0,0.15);border-radius:3px;}
.ds-chat-toggle{position:absolute;top:8px;right:8px;z-index:2;color:rgba(0,0,0,0.45);}
.ds-chat-col.collapsed .ds-chat-toggle{position:static;margin:8px auto 0;}

.dots-chat{display:flex;flex-direction:column;height:100%;min-height:0;}
.dots-chat-head{flex:0 0 auto;padding:10px 14px;border-bottom:1px solid #f0f0f0;}
.dots-chat-title{font-size:14px;font-weight:600;color:rgba(0,0,0,0.88);display:inline-flex;align-items:center;gap:8px;}
.dots-chat-body{flex:1;min-height:0;overflow-y:auto;padding:12px;display:flex;flex-direction:column;gap:10px;background:#fafafa;}
.dots-chat-body::-webkit-scrollbar{width:6px;}
.dots-chat-body::-webkit-scrollbar-thumb{background:rgba(0,0,0,0.15);border-radius:3px;}
.dots-chat-input{flex:0 0 auto;display:flex;gap:8px;padding:10px 12px;border-top:1px solid #f0f0f0;align-items:flex-end;background:#fff;}
.dots-chat-empty{font-size:12px;color:rgba(0,0,0,0.45);text-align:center;padding:24px 8px;}

.dots-msg{display:flex;gap:8px;}
.dots-msg-user{flex-direction:row-reverse;}
.dots-msg-avatar{flex:0 0 auto;width:26px;height:26px;border-radius:50%;display:inline-flex;align-items:center;justify-content:center;font-size:13px;}
.dots-msg-user .dots-msg-avatar{color:#fff;background:#1677ff;}
.dots-msg-assistant .dots-msg-avatar{color:#1677ff;background:#e6f4ff;border:1px solid #bae0ff;}
.dots-msg-bubble{max-width:82%;padding:8px 10px;border-radius:8px;font-size:13px;line-height:1.6;word-break:break-word;}
.dots-msg-user .dots-msg-bubble{background:#e6f4ff;border:1px solid #bae0ff;}
.dots-msg-assistant .dots-msg-bubble{background:#fff;border:1px solid #f0f0f0;}
.dots-msg-bubble p{margin:0 0 6px;}
.dots-msg-bubble p:last-child{margin-bottom:0;}
.dots-typing{color:rgba(0,0,0,0.45);}
.dots-msg-proactive{font-size:11px;color:#1677ff;font-weight:600;margin-bottom:4px;}
.dots-msg-time{font-size:11px;color:rgba(0,0,0,0.35);margin-top:6px;text-align:right;font-variant-numeric:tabular-nums;}

.dots-announce{background:#e6f4ff;border:1px solid #bae0ff;border-radius:8px;padding:10px 12px;}
.dots-announce-head{font-size:12px;color:#1677ff;font-weight:600;display:flex;align-items:center;gap:6px;margin-bottom:6px;}
.dots-announce-text{font-size:13px;color:rgba(0,0,0,0.88);margin-bottom:8px;}
.dots-announce-text b{color:#ff4d4f;}
.dots-announce-list{display:flex;flex-direction:column;gap:6px;}
.dots-announce-item{display:flex;align-items:center;gap:8px;font-size:12px;color:rgba(0,0,0,0.65);padding:6px 8px;border-radius:6px;background:#fff;}
.dots-announce-dot{width:6px;height:6px;border-radius:50%;background:#ff4d4f;flex:0 0 auto;}
.dots-announce-name{flex:1;min-width:0;word-break:break-all;}
.dots-announce-container{color:rgba(0,0,0,0.45);}
`;

const useClock = (): Date => {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = setInterval(() => setNow(new Date()), 1000);
    return () => clearInterval(t);
  }, []);
  return now;
};

const pad2 = (n: number): string => String(n).padStart(2, '0');

/** 独立时钟组件：把每秒 tick 的 state 局限在时钟内部，避免父组件每秒重渲染整个值守大屏 */
const Clock: React.FC = () => {
  const now = useClock();
  return (
    <div className="ds-clock">
      <div className="ds-clock-time">{`${pad2(now.getHours())}:${pad2(now.getMinutes())}:${pad2(now.getSeconds())}`}</div>
      <div className="ds-clock-date">{`${now.getFullYear()}-${pad2(now.getMonth() + 1)}-${pad2(now.getDate())}`}</div>
    </div>
  );
};

/** 右上角登录用户信息（默认头像 = 人头图标 + 账号名） */
const UserBadge: React.FC = () => {
  const username = getUsername() || '未登录';
  return (
    <span className="ds-user">
      <Avatar size={32} icon={<UserOutlined />} style={{ background: '#1677ff' }} />
      <span className="ds-user-name">{username}</span>
    </span>
  );
};

const OntomindDots: React.FC = () => {
  const [tab, setTab] = useState<DotsTab>('proactive');
  const [focusSignal, setFocusSignal] = useState<{ id: string; ts: number }>();
  const [chatCollapsed, setChatCollapsed] = useState(false);
  // 平铺：值守助手铺满整个页面（隐藏主动值守内容），再次点击还原到当前宽度
  const [chatFull, setChatFull] = useState(false);
  const isBig = tab === 'proactive';

  const focusAlert = useCallback((id: string) => setFocusSignal({ id, ts: Date.now() }), []);

  const segmented = (
    <Segmented<DotsTab>
      size="large"
      value={tab}
      onChange={(v) => setTab(v)}
      options={[
        { value: 'proactive', label: '主动值守', icon: <ThunderboltOutlined /> },
        { value: 'modeling', label: '交互式本体建模', icon: <EditOutlined /> },
      ]}
    />
  );

  return (
    <ConfigProvider theme={isBig ? BIG_THEME : undefined}>
      <style>{BIG_SCREEN_CSS}</style>
      {isBig ? (
        <div className="ds-screen">
          <div className="ds-topnav">{segmented}</div>
          <header className="ds-header">
            <div className="ds-header-left">
              <span className="ds-logo"><RobotOutlined /></span>
              <div>
                <div className="ds-title">Ontomind Dots 小智 · 主动值守</div>
              </div>
            </div>
            <div className="ds-header-right">
              <UserBadge />
              <Clock />
            </div>
          </header>
          <div className="ds-proactive-body">
            <aside className={`ds-chat-col${chatCollapsed ? ' collapsed' : ''}${chatFull ? ' full' : ''}`}>
              {chatCollapsed ? (
                <Button
                  type="text"
                  className="ds-chat-toggle"
                  icon={<MenuUnfoldOutlined />}
                  onClick={() => setChatCollapsed(false)}
                  title="展开值守助手"
                />
              ) : (
                <DotsChat
                  onFocusAlert={focusAlert}
                  chatFull={chatFull}
                  onToggleFull={() => { setChatFull(v => !v); setChatCollapsed(false); }}
                  onCollapse={() => { setChatCollapsed(true); setChatFull(false); }}
                />
              )}
            </aside>
            {!chatFull && (
              <div className="ds-main-col">
                <ProactiveTab focusSignal={focusSignal} />
              </div>
            )}
          </div>
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', height: 'calc(100vh - 96px)', gap: 16, overflow: 'hidden' }}>
          <div className="ds-topnav">{segmented}</div>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 12 }}>
            <div className="ds-header-left">
              <span className="ds-logo"><RobotOutlined /></span>
              <div className="ds-title">Ontomind Dots 小智 · 交互式本体建模</div>
            </div>
            <UserBadge />
          </div>
          <ModelingTab />
        </div>
      )}
    </ConfigProvider>
  );
};

export default OntomindDots;
