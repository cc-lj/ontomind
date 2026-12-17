import React, { useRef } from 'react';
import type { WorkshopWidget } from '@workshop/types';
import { useWidgetEvents } from './useWidgetEvents';
import ObjectTableWidget from './ObjectTableWidget';
import ObjectDetailWidget from './ObjectDetailWidget';
import MetricCardWidget from './MetricCardWidget';
import ButtonGroupWidget from './ButtonGroupWidget';
import FilterBarWidget from './FilterBarWidget';
import ChartWidget from './ChartWidget';
import ActionFormWidget from './ActionFormWidget';
import MarkdownTextWidget from './MarkdownTextWidget';
import TextInputWidget from './TextInputWidget';
import NumberInputWidget from './NumberInputWidget';
import DatePickerWidget from './DatePickerWidget';
import SwitchInputWidget from './SwitchInputWidget';
import EnumSelectorWidget from './EnumSelectorWidget';
import StringSelectorWidget from './StringSelectorWidget';
import ImageWidget from './ImageWidget';
import PivotTableWidget from './PivotTableWidget';
import TabsWidget from './TabsWidget';
import MapWidget from './MapWidget';
import GanttWidget from './GanttWidget';
import GraphWidget from './GraphWidget';
import IFrameWidget from './IFrameWidget';

interface Props { widget: WorkshopWidget; }

const WidgetWithEvents: React.FC<Props> = ({ widget }) => {
  const ref = useRef<HTMLDivElement>(null);
  // 让事件配置生效：on-click、on-load 等 trigger → effect 执行
  useWidgetEvents(widget, ref);

  return <div ref={ref} style={{ width: '100%' }}>{renderWidget(widget)}</div>;
};

function renderWidget(widget: WorkshopWidget) {
  const shared = { widget };
  switch (widget.type) {
    case 'object-table':   return <ObjectTableWidget {...shared} />;
    case 'object-detail':  return <ObjectDetailWidget {...shared} />;
    case 'metric-card':    return <MetricCardWidget {...shared} />;
    case 'button-group':   return <ButtonGroupWidget {...shared} />;
    case 'filter-bar':     return <FilterBarWidget {...shared} />;
    case 'chart':          return <ChartWidget {...shared} />;
    case 'action-form':    return <ActionFormWidget {...shared} />;
    case 'markdown-text':  return <MarkdownTextWidget {...shared} />;
    case 'text-input':     return <TextInputWidget {...shared} />;
    case 'number-input':   return <NumberInputWidget {...shared} />;
    case 'date-picker':    return <DatePickerWidget {...shared} />;
    case 'switch-input':   return <SwitchInputWidget {...shared} />;
    case 'enum-selector':  return <EnumSelectorWidget {...shared} />;
    case 'string-selector':return <StringSelectorWidget {...shared} />;
    case 'image':          return <ImageWidget {...shared} />;
    case 'pivot-table':    return <PivotTableWidget {...shared} />;
    case 'tabs':           return <TabsWidget {...shared} />;
    case 'map':            return <MapWidget {...shared} />;
    case 'gantt':          return <GanttWidget {...shared} />;
    case 'graph':          return <GraphWidget {...shared} />;
    case 'iframe':         return <IFrameWidget {...shared} />;
    default:               return <div style={{ padding: 16, color: '#999' }}>未知 Widget: {widget.type}</div>;
  }
}

export default WidgetWithEvents;
