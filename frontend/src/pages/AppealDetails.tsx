import type { components } from '../api/schema'
import { displayTime } from './time'

import { appealLabel, appealReasons, appealStatuses, creditReasons } from './appealLabels'

export default function AppealDetails({ appeal }: { appeal: components['schemas']['Appeal'] }) {
  const evidence = appeal.evidence
  return <div className="space-y-2 break-words">
    <div className="space-y-1">
      <p className="sw-muted text-xs font-medium">{appealLabel(appeal.id)}</p>
      <h3 className="flex flex-wrap gap-x-3 gap-y-1 font-semibold text-heading">
        <span>{appealReasons[appeal.reason_type]}申诉</span>{' '}
        <span>{appealStatuses[appeal.status]}</span>{' '}
        <span>提交于 {displayTime(appeal.created_at)}</span>
      </h3>
    </div>
    <p>{appeal.description}</p>
    <details>
      <summary>查看扣分事实与历史规则</summary>
      {evidence ? <>
        <p className="flex flex-wrap gap-x-4 gap-y-1">
          <span>事件时间：{displayTime(evidence.occurred_at)}</span>{' '}
          <span>原因：{creditReasons[evidence.reason_code] ?? '计分记录'}</span>
        </p>
        <p className="flex flex-wrap gap-x-4 gap-y-1">
          <span>本次分值：{evidence.delta} 分</span>{' '}
          {evidence.description && <span>说明：{evidence.description}</span>}
        </p>
        {evidence.rule_snapshot
          ? <p className="flex flex-wrap gap-x-4 gap-y-1">
            <span>事件时规则：{evidence.rule_snapshot.description}</span>{' '}
            <span>规则分值 {evidence.rule_snapshot.delta} 分</span>
          </p>
          : <p>未找到当时的计分规则</p>}
      </> : <p>未找到对应扣分记录</p>}
    </details>
    {appeal.reply && <p className="whitespace-pre-wrap">处理结果：{appeal.reply}</p>}
    {appeal.decided_by && <p>处理人：{appeal.decided_by}</p>}
    {appeal.decided_at && <p>处理时间：{displayTime(appeal.decided_at)}</p>}
  </div>
}
