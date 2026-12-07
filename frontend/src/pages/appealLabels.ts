import type { components } from '../api/schema'

export const appealReasons: Record<components['schemas']['AppealReasonType'], string> = {
  SYSTEM_ERROR: '系统错误', EXEMPTION: '申请豁免', OTHER: '其他',
}
export const appealStatuses: Record<components['schemas']['AppealStatus'], string> = {
  OPEN: '待处理', REVERSED: '已冲正', REJECTED: '已驳回',
}
