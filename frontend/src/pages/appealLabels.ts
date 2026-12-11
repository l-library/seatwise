import type { components } from '../api/schema'

export const creditReasons: Record<string, string> = {
  NO_SHOW: '超过签到宽限期未签到', AWAY_TIMEOUT: '暂离超时未归',
  CHECK_OUT: '按时主动离座', APPEAL_REVERSAL: '申诉通过冲正',
}

export const appealReasons: Record<components['schemas']['AppealReasonType'], string> = {
  SYSTEM_ERROR: '系统错误', EXEMPTION: '申请豁免', OTHER: '其他',
}
export const appealStatuses: Record<components['schemas']['AppealStatus'], string> = {
  OPEN: '待处理', REVERSED: '已冲正', REJECTED: '已驳回',
}
