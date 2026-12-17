import type { components } from '../api/schema'

export const creditReasons: Record<string, string> = {
  NO_SHOW: '未按时签到', AWAY_TIMEOUT: '暂离超时未归',
  CHECK_OUT: '按时主动离座', SESSION_END: '时段结束',
  FORCED_RELEASE: '管理员释放', USER_CANCEL: '取消预约',
  APPEAL_REVERSAL: '申诉通过退分',
}

export const appealReasons: Record<components['schemas']['AppealReasonType'], string> = {
  SYSTEM_ERROR: '系统错误', EXEMPTION: '申请豁免', OTHER: '其他',
}
export const appealStatuses: Record<components['schemas']['AppealStatus'], string> = {
  OPEN: '待处理', REVERSED: '已纠正', REJECTED: '已驳回',
}

export function appealNumber(id: string) {
  return /^ap_([1-9]\d*)$/.exec(id)?.[1]
}

export function appealLabel(id: string) {
  const number = appealNumber(id)
  return number ? `申诉 #${number}` : '申诉记录'
}

export function appealDetailLabel(id: string) {
  const number = appealNumber(id)
  return number ? `处理详情 #${number}` : '处理详情'
}
