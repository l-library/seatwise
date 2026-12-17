import { useState, type FormEvent } from 'react'
import { apiGet, apiPost } from '../api/client'
import type { components } from '../api/schema'
import { authOptions, readSession } from '../auth/session'
import ForbiddenPage from './ForbiddenPage'
import PageFrame from './PageFrame'
import RequestError from './RequestError'
import { useQuery, useWrite } from './requestState'

type Model = components['schemas']['ModelInfo']
const families = {
  DAILY_DEMAND: '日需求',
  OCCUPANCY: '区域占用',
  FIND_SEAT: '找座概率',
  STAY_DURATION: '停留时长',
  NO_SHOW: '爽约',
  WASTE: '期望浪费',
}
const statuses = { ACTIVE: '生效中', CANDIDATE: '候选', ROLLED_BACK: '已回滚' }
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
const nonempty = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0
const date = (value: unknown): value is string => typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value
async function loadModels(signal: AbortSignal): Promise<Model[]> {
  const data: unknown = await apiGet('/admin/models', authOptions(AbortSignal.any([signal, AbortSignal.timeout(5_000)])))
  if (!object(data) || !Array.isArray(data.items) || !data.items.every((item: unknown) => object(item) && nonempty(item.model_version) &&
    typeof item.family === 'string' && Object.hasOwn(families, item.family) && typeof item.status === 'string' && Object.hasOwn(statuses, item.status) &&
    object(item.metrics) && object(item.gates) && (item.trained_on === undefined || (object(item.trained_on) &&
      date(item.trained_on.from) && date(item.trained_on.to) && item.trained_on.from <= item.trained_on.to))) ||
    new Set(data.items.map((item: Model) => item.model_version)).size !== data.items.length) throw new Error('模型列表口径不完整，无法安全切换。')
  const models = data.items as Model[]
  if (Object.keys(families).some((family) => models.filter((item) => item.family === family && item.status === 'ACTIVE').length > 1)) throw new Error('同一模型族存在多个生效版本，无法安全切换。')
  return models
}
function eligible(model: Model): boolean {
  if (model.metrics.baseline === true) return true
  const required = model.family === 'DAILY_DEMAND' ? ['g1'] : ['g2', 'g3']
  return required.every((key) => model.gates[key] === 'PASS') && Object.values(model.gates).every((value) => value === 'PASS')
}
function metrics(model: Model) {
  const format = (key: keyof components['schemas']['ModelMetrics'], unit = '', percent = false, max?: number) => {
    const value: unknown = model.metrics[key]
    if (value == null) return '未提供'
    if (typeof value !== 'number' || !Number.isFinite(value) || (key !== 'relative_gain' && value < 0) || (max !== undefined && value > max)) return '格式无效'
    return `${Number((value * (percent ? 100 : 1)).toFixed(4))}${unit}`
  }
  const unit = model.family === 'DAILY_DEMAND' ? ' 人次'
    : model.family === 'OCCUPANCY' ? '（比例）'
      : model.family === 'STAY_DURATION' ? '（分钟）'
        : model.family === 'NO_SHOW' ? '（概率）'
          : model.family === 'WASTE' ? '（座·分钟）' : '（概率误差）'
  return <dl className="grid grid-cols-[auto_minmax(0,1fr)] gap-x-4 gap-y-1 text-sm">
    <dt>MAE</dt><dd className="break-words text-right">{format('mae', unit)}</dd>
    <dt>Persistence MAE</dt><dd className="break-words text-right">{format('persistence_mae', unit)}</dd>
    <dt>相对改善</dt><dd className="text-right">{format('relative_gain', '%', true)}</dd>
    <dt>校准偏差</dt><dd className="text-right">{format('calibration_gap_pp', ' pp')}</dd>
    <dt>覆盖率</dt><dd className="text-right">{format('coverage', '%', true, 1)}</dd>
  </dl>
}
function Models() {
  const [revision, setRevision] = useState(0)
  const [selected, setSelected] = useState<Model>()
  const [reason, setReason] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [notice, setNotice] = useState('')
  const [validation, setValidation] = useState('')
  const models = useQuery(loadModels, revision)
  const write = useWrite()
  const current = 'data' in models ? models.data.find((item) => item.model_version === selected?.model_version) : undefined
  const canActivate = current && current.status !== 'ACTIVE' && eligible(current)
  function edited() { write.edited(); setValidation(''); setNotice('') }
  async function activate(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!current || !canActivate) return setValidation('模型已变化或发布闸门未通过，请刷新列表核对。')
    if (!reason.trim() || !confirmed) return setValidation('请填写切换理由，并明确确认。')
    const target = current
    const result = await write.run(async (idempotencyKey, signal) => {
      const response: unknown = await apiPost('/admin/models/{model_version}/activate', { reason: reason.trim(), confirm: true }, {
        ...authOptions(signal), idempotencyKey, pathParams: { model_version: target.model_version },
      })
      if (!object(response) || response.model_version !== target.model_version || response.status !== 'ACTIVE') throw new Error('切换结果口径异常，请保留原内容重试或核对当前生效模型。')
      return response
    })
    if (result) {
      setNotice(`服务端已确认切换至 ${target.model_version}，仅影响${families[target.family]}模型族；列表将重新读取。`)
      setSelected(undefined); setReason(''); setConfirmed(false); setRevision((value) => value + 1)
    }
  }
  return <section className="space-y-4">
    <h2 className="sw-title">模型运维</h2>
    <p>按模型族分别切换生效指针，不修改预约或信用数据。模型训练在离线环境完成。</p>
    <p className="text-xs sw-muted">G1：日需求相对改善至少 20%；G2：半小时前瞻不劣于 persistence 的 110%，校准偏差不超过 5 pp；G3：覆盖率至少 90%。发布资格由服务端闸门决定。</p>
    {notice && <p role="status" className="sw-card">{notice}</p>}
    <fieldset className="min-w-0 space-y-4" disabled={write.pending}>
      <button type="button" className="sw-button" disabled={models.loading} onClick={() => setRevision((value) => value + 1)}>刷新模型列表</button>
      {models.loading ? <p role="status">正在读取模型版本…</p> : 'error' in models ? <RequestError error={models.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!models.data.length && <p className="sw-card">暂无模型版本。</p>}
        <ul className="grid gap-4 lg:grid-cols-2">{models.data.map((model) => <li className="sw-card break-words" key={model.model_version}>
          <h3 className="font-semibold text-heading">{model.model_version}</h3>
          <p>{families[model.family]} · {statuses[model.status]}</p>
          <p className="text-xs sw-muted">训练区间：{model.trained_on?.from && model.trained_on.to ? `${model.trained_on.from} – ${model.trained_on.to}` : '未提供'}</p>
          {metrics(model)}
          <p>发布闸门：{Object.entries(model.gates).map(([key, value]) => `${key}：${value === 'PASS' ? '通过' : value === 'FAIL' ? '未通过' : '未知'}`).join(' · ') || '未提供'}</p>
          {!eligible(model) && <p className="text-sm sw-muted">发布闸门未通过或不完整，不可切换。</p>}
          {model.status !== 'ACTIVE' && <button type="button" className="sw-button" disabled={!eligible(model)} aria-pressed={selected?.model_version === model.model_version} onClick={() => {
            edited(); setSelected(model); setReason(''); setConfirmed(false)
          }}>{model.status === 'ROLLED_BACK' ? '回滚到' : '切换到'} {model.model_version}</button>}
        </li>)}</ul>
      </>}
      {selected && <form className="sw-card" onSubmit={activate}>
        <h3 className="font-semibold text-heading">切换确认：{selected.model_version}</h3>
        <p>仅替换{families[selected.family]}模型族的生效指针，其他模型族不变。回滚也是一次新切换。</p>
        <label className="sw-field">模型切换理由<input required value={reason} onChange={(event) => { setReason(event.target.value); edited() }} /></label>
        <label className="flex items-start gap-2"><input type="checkbox" className="mt-1.5" required checked={confirmed} onChange={(event) => { setConfirmed(event.target.checked); edited() }} />我已核对发布闸门，确认切换该模型族</label>
        <div className="flex flex-wrap gap-2"><button className="sw-primary" disabled={!canActivate}>{write.pending ? '切换中…' : '确认切换模型'}</button>
          <button type="button" className="sw-button" onClick={() => { edited(); setSelected(undefined) }}>取消切换</button></div>
        {validation && <p role="alert" className="sw-error">{validation}</p>}
        <RequestError error={write.error} />
      </form>}
    </fieldset>
  </section>
}
export default function OpsShell() {
  if (readSession()?.role !== 'OPERATOR') return <ForbiddenPage />
  return <PageFrame title="运维端" links={[{ to: '/ops', label: '模型运维' }, { to: '/ops/controls', label: '开关与告警' }]}><Models /></PageFrame>
}
