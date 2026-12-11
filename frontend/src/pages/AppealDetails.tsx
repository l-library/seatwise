import type { components } from '../api/schema'
import { displayTime } from './time'

import { appealReasons, appealStatuses, creditReasons } from './appealLabels'

export default function AppealDetails({ appeal }: { appeal: components['schemas']['Appeal'] }) {
  const evidence = appeal.evidence
  return <div className="space-y-2 break-words">
    <p>{appealStatuses[appeal.status]} · 提交于 {displayTime(appeal.created_at)}</p>
    <p>{appealReasons[appeal.reason_type]}：{appeal.description}</p>
    <details>
      <summary>查看扣分事实与历史规则</summary>
      {evidence ? <>
        <p>事件：{displayTime(evidence.occurred_at)} · {creditReasons[evidence.reason_code] ?? '计分记录'} · 政策版本 {evidence.policy_version ?? '未知'}</p>
        <p>实际记账值：{evidence.delta} 分{evidence.description && ` · ${evidence.description}`}</p>
        {evidence.rule_snapshot
          ? <p>事件时规则：{evidence.rule_snapshot.description} · 规则分值 {evidence.rule_snapshot.delta} 分</p>
          : <p>历史规则快照缺失</p>}
      </> : <p>历史扣分记录缺失</p>}
    </details>
    {appeal.reply && <p className="whitespace-pre-wrap">裁决回复：{appeal.reply}</p>}
    {appeal.decided_by && <p>裁决人：{appeal.decided_by}</p>}
    {appeal.decided_at && <p>裁决时间：{displayTime(appeal.decided_at)}</p>}
  </div>
}
