import React, { useState, useEffect } from 'react';
import { Modal, Switch, Select, Input, Descriptions, Space, Tag, message, Alert, Button } from 'antd';
import { ClockCircleOutlined, PlayCircleOutlined } from '@ant-design/icons';
import { updatePipelineSchedule, getPipelineSchedule, triggerRunNow } from '@/api/instantiation';
import type { PipelineTask } from '@/types/instantiation';

const { Option } = Select;

interface ScheduleModalProps {
  visible: boolean;
  task: PipelineTask | null;
  onClose: () => void;
}

/** 后端返回无时区 ISO 字符串（北京时间），这里按浏览器本地时区格式化展示 */
const formatDateTime = (value?: string | null) =>
  value ? new Date(value).toLocaleString('zh-CN') : '';

const CRON_PRESETS: { label: string; value: string; cron: string }[] = [
  { label: '每小时', value: 'hourly', cron: '0 0 * * * ?' },
  { label: '每6小时', value: 'every6h', cron: '0 0 */6 * * ?' },
  { label: '每12小时', value: 'every12h', cron: '0 0 */12 * * ?' },
  { label: '每天（凌晨2点）', value: 'daily', cron: '0 0 2 * * ?' },
  { label: '每周（周一凌晨3点）', value: 'weekly', cron: '0 0 3 * * 1' },
  { label: '自定义', value: 'custom', cron: '' },
];

const ScheduleModal: React.FC<ScheduleModalProps> = ({ visible, task, onClose }) => {
  const [enabled, setEnabled] = useState(false);
  const [preset, setPreset] = useState('daily');
  const [cronExpression, setCronExpression] = useState('0 0 2 * * ?');
  const [loading, setLoading] = useState(false);
  const [runNowLoading, setRunNowLoading] = useState(false);
  const [lastRun, setLastRun] = useState<string | null>(null);
  const [nextRun, setNextRun] = useState<string | null>(null);

  // 记录是否已在 Step1 配置过抽取规则（仅用于展示摘要）
  const [extractRuleSummary, setExtractRuleSummary] = useState<string | null>(null);

  useEffect(() => {
    if (visible && task) {
      loadSchedule();
    }
  }, [visible, task]);

  const loadSchedule = async () => {
    if (!task) return;
    try {
      const data = await getPipelineSchedule(task.id);
      setEnabled(data.scheduleEnabled || false);
      // 优先用后端算好的「最近一次执行结束」（含失败/最终推理完成），回退到调度水位
      setLastRun(data.lastExecutedAt || data.lastScheduledRunAt || null);
      setNextRun(data.nextScheduledRunAt || null);
      if (data.scheduleCron) {
        setCronExpression(data.scheduleCron);
        const matched = CRON_PRESETS.find((p) => p.cron === data.scheduleCron);
        setPreset(matched ? matched.value : 'custom');
      }
      // 读取数据抽取规则摘要（只在 Step1 配置，此处只读展示）
      if (data.timeFilterConfig) {
        try {
          const tfc = typeof data.timeFilterConfig === 'string'
            ? JSON.parse(data.timeFilterConfig)
            : data.timeFilterConfig;
          const parts: string[] = [];
          if (tfc.extractMode === 'full') {
            parts.push('全量抽取');
          } else if (tfc.extractMode === 'incremental') {
            if (tfc.incrementalMode === 'customSql') {
              parts.push('增量抽取（自定义SQL）');
            } else {
              parts.push('增量抽取（按时间列）');
            }
          }
          const overrideCount = Object.keys(tfc.tableOverrides || {}).length;
          if (overrideCount > 0) {
            parts.push(`${overrideCount} 张表有独立规则`);
          }
          setExtractRuleSummary(parts.join('，'));
        } catch {
          setExtractRuleSummary(null);
        }
      }
    } catch {
      // ignore
    }
  };

  const handlePresetChange = (val: string) => {
    setPreset(val);
    const found = CRON_PRESETS.find((p) => p.value === val);
    if (found && found.cron) {
      setCronExpression(found.cron);
    }
  };

  const handleRunNow = async () => {
    if (!task) return;
    setRunNowLoading(true);
    try {
      const data = await triggerRunNow(task.id);
      message.success(data?.message || '已触发立即执行，任务在后台静默运行');
    } catch (err: any) {
      message.error(err?.response?.data?.message || err?.message || '执行失败');
    } finally {
      setRunNowLoading(false);
    }
  };

  const handleSave = async () => {
    if (!task) return;
    setLoading(true);
    try {
      await updatePipelineSchedule(task.id, {
        scheduleEnabled: enabled,
        scheduleCron: cronExpression,
      });
      message.success('定时调度配置已更新');
      onClose();
    } catch (err: any) {
      message.error(err?.response?.data?.message || err?.message || '保存失败');
    } finally {
      setLoading(false);
    }
  };

  return (
    <Modal
      title={
        <Space>
          <ClockCircleOutlined />
          <span>定时调度配置 — {task?.name}</span>
        </Space>
      }
      open={visible}
      onOk={handleSave}
      onCancel={onClose}
      confirmLoading={loading}
      okText="保存"
      cancelText="取消"
      width={520}
    >
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        <Alert
          type="info"
          message={'调度器会按周期自动执行"生成 + 加载"完整流程，从源数据库读取最新数据并写入 TDB2。'}
          showIcon
          style={{ fontSize: 12 }}
        />

        <div>
          <Space>
            <span>启用定时调度：</span>
            <Switch checked={enabled} onChange={setEnabled} />
            {enabled && <Tag color="processing">已启用</Tag>}
          </Space>
        </div>

        {enabled && (
          <>
            <div>
              <div style={{ marginBottom: 4 }}>执行频率：</div>
              <Select value={preset} onChange={handlePresetChange} style={{ width: '100%' }}>
                {CRON_PRESETS.map((p) => (
                  <Option key={p.value} value={p.value}>{p.label}</Option>
                ))}
              </Select>
            </div>

            {preset === 'custom' && (
              <div>
                <div style={{ marginBottom: 4 }}>Cron 表达式（6位：秒 分 时 日 月 周）：</div>
                <Input
                  value={cronExpression}
                  onChange={(e) => setCronExpression(e.target.value)}
                  placeholder="0 0 */6 * * ?"
                  style={{ fontFamily: 'monospace' }}
                />
                <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                  示例: "0 0 */6 * * ?" 每6小时 | "0 30 9 * * ?" 每天9:30 | "0 0 2 * * 1" 每周一凌晨2点
                </div>
              </div>
            )}

            {/* 数据抽取规则摘要 — 在 Step1 流水线配置中编辑 */}
            {extractRuleSummary && (
              <Alert
                type="success"
                message={
                  <span style={{ fontSize: 12 }}>
                    数据抽取规则已在流水线配置中设置：<strong>{extractRuleSummary}</strong>。如需修改请返回 Step1 编辑。
                  </span>
                }
                showIcon
                style={{ fontSize: 12 }}
              />
            )}
            {!extractRuleSummary && (
              <Alert
                type="warning"
                message={
                  <span style={{ fontSize: 12 }}>
                    尚未配置数据抽取规则，默认使用全量抽取。可返回 Step1 流水线配置中设置抽取规则。
                  </span>
                }
                showIcon
                style={{ fontSize: 12 }}
              />
            )}

            <Descriptions column={1} size="small" bordered>
              {lastRun && (
                <Descriptions.Item label="上次执行">{formatDateTime(lastRun)}</Descriptions.Item>
              )}
              {nextRun && (
                <Descriptions.Item label="下次执行">{formatDateTime(nextRun)}</Descriptions.Item>
              )}
              {!nextRun && (
                <Descriptions.Item label="下次执行">
                  <span style={{ color: '#999' }}>保存后自动计算</span>
                </Descriptions.Item>
              )}
            </Descriptions>

            <div style={{ padding: '12px', background: '#f6ffed', borderRadius: 6, border: '1px solid #b7eb8f' }}>
              <div style={{ fontSize: 12, color: '#52c41a', marginBottom: 8, fontWeight: 500 }}>
                测试当前调度配置的效果，立即在后台执行一次完整流水线
              </div>
              <Button
                type="primary"
                size="small"
                icon={<PlayCircleOutlined />}
                loading={runNowLoading}
                onClick={handleRunNow}
                block
              >
                立即执行一次
              </Button>
            </div>
          </>
        )}
      </Space>
    </Modal>
  );
};

export default ScheduleModal;
