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
  DAILY_DEMAND_7D: '7天需求比例',
  ZONE_FORECAST_7D: '7天占用与找座',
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
    new Set(data.items.map((item: Model) => item.model_version)).size !== data.items.length) throw new Error('模型列表读取失败，请刷新。')
  const models = data.items as Model[]
  if (Object.keys(families).some((family) => models.filter((item) => item.family === family && item.status === 'ACTIVE').length > 1)) throw new Error('同类模型存在多个运行版本，请刷新状态。')
  return models
}
function eligible(model: Model): boolean {
  return model.release_eligible === true
}
function metrics(model: Model) {
  const entries = [
    ['mae', '平均预测误差', 1, ''], ['persistence_mae', '对照方案误差', 1, ''],
    ['relative_gain', '相对提升', 100, '%'], ['calibration_gap_pp', '概率偏差', 1, ' 个百分点'],
    ['coverage', '数据覆盖', 100, '%'],
  ] as const
  return <dl className="space-y-1 text-sm">{entries.flatMap(([key, label, scale, unit]) => {
    const value = model.metrics[key]
    if (value === undefined || value === null) return []
    const valid = typeof value === 'number' && Number.isFinite(value) && (key === 'relative_gain' || value >= 0) && (key !== 'coverage' || value <= 1)
    return [<div key={key} className="flex justify-between gap-3"><dt>{label}</dt><dd>{valid ? `${Number((value * scale).toFixed(2))}${unit}` : '格式无效'}</dd></div>]
  })}</dl>
}
function ModelCard({ model, label, select }: { model: Model; label: string; select: (model: Model) => void }) {
  return <article className="sw-card min-w-0 break-words">
    <p className="text-sm font-medium text-brand">{label}</p><h4 className="font-semibold text-heading">{model.model_version}</h4>
    <p>{eligible(model) ? '发布检查通过' : '发布检查未通过'}</p>
    {model.status !== 'ACTIVE' && eligible(model) && <button type="button" className="sw-button" onClick={() => select(model)}>{model.status === 'ROLLED_BACK' ? '回滚到' : '切换到'} {model.model_version}</button>}
    <details><summary className="sw-link text-sm">版本详情</summary>
      {model.trained_on && <p className="text-xs sw-muted">训练日期：{model.trained_on.from} 至 {model.trained_on.to}</p>}
      {metrics(model)}
    </details>
  </article>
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
    if (!current || !canActivate) return setValidation('该版本当前不可切换，请刷新模型列表。')
    if (!reason.trim() || !confirmed) return setValidation('请填写切换理由，并明确确认。')
    const target = current
    const result = await write.run(async (idempotencyKey, signal) => {
      const response: unknown = await apiPost('/admin/models/{model_version}/activate', { reason: reason.trim(), confirm: true }, {
        ...authOptions(signal), idempotencyKey, pathParams: { model_version: target.model_version },
      })
      if (!object(response) || response.model_version !== target.model_version || response.status !== 'ACTIVE') throw new Error('切换结果读取失败，请重试或查看当前运行版本。')
      return response
    })
    if (result) {
      setNotice(`${families[target.family]}已切换至 ${target.model_version}。`)
      setSelected(undefined); setReason(''); setConfirmed(false); setRevision((value) => value + 1)
    }
  }
  return <section className="space-y-4">
    <h2 className="sw-title">模型运维</h2>
    {notice && <p role="status" className="sw-card">{notice}</p>}
    <fieldset className="min-w-0 space-y-4" disabled={write.pending}>
      <button type="button" className="sw-button" disabled={models.loading} onClick={() => setRevision((value) => value + 1)}>刷新模型列表</button>
      {models.loading ? <p role="status">正在读取模型版本…</p> : 'error' in models ? <RequestError error={models.error} retry={() => setRevision((value) => value + 1)} /> : <>
        {!models.data.length && <p className="sw-card">暂无模型版本。</p>}
        {Object.entries(families).filter(([family]) => family !== 'DAILY_DEMAND_7D').map(([family, label]) => {
          const versions = models.data.filter((model) => model.family === family)
          if (!versions.length) return null
          const active = versions.find((model) => model.status === 'ACTIVE')
          const stable = versions.find((model) => model.previous_stable && eligible(model))
          const history = versions.filter((model) => model !== active && model !== stable)
          const select = (model: Model) => { edited(); setSelected(model); setReason(''); setConfirmed(false) }
          return <section key={family} className="space-y-3" aria-label={`${label}模型`}>
            <h3 className="font-semibold text-heading">{label}</h3>
            <div className="grid gap-3 sm:grid-cols-2">
              {active ? <ModelCard model={active} label="当前运行" select={select} /> : <p className="sw-card">尚未启用</p>}
              {stable && <ModelCard model={stable} label="上一稳定版本" select={select} />}
            </div>
            {!!history.length && <details><summary className="sw-link">候选与历史版本（{history.length}）</summary>
              <div className="grid gap-3 pt-3 sm:grid-cols-2">{history.map((model) => <ModelCard key={model.model_version} model={model} label={statuses[model.status]} select={select} />)}</div>
            </details>}
          </section>
        })}
      </>}
      {selected && <form className="sw-card" onSubmit={activate}>
        <h3 className="font-semibold text-heading">切换确认：{selected.model_version}</h3>
        <label className="sw-field">模型切换理由<input required value={reason} onChange={(event) => { setReason(event.target.value); edited() }} /></label>
        <label className="flex items-start gap-2"><input type="checkbox" className="mt-1.5" required checked={confirmed} onChange={(event) => { setConfirmed(event.target.checked); edited() }} />确认将此版本用于{families[selected.family]}</label>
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
