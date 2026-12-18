import { useCallback, useState, type FormEvent } from 'react'
import { apiGet, apiGetReportCsv } from '../../api/client'
import type { components } from '../../api/schema'
import { authOptions } from '../../auth/session'
import RequestError from '../RequestError'
import { useQuery, useWrite } from '../requestState'
import { shiftDate } from '../time'

type Metric = components['schemas']['Metric']
type ReportKey = components['schemas']['ReportResponse']['report_key']
const reportLabels: Record<ReportKey, string> = { utilization: '利用率', waste: '浪费', violation: '违规分布' }
const metricLabels: Record<Metric['key'], string> = {
  effective_utilization: '有效利用率', waste_seat_minutes: '空置损失', find_seat_failure_rate: '找座失败率', floor_imbalance: '区域利用率差距',
}
const loadZones = (signal: AbortSignal) => apiGet('/zones', authOptions(signal))
const percent = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 2 })
function metricValue(metric: Metric, value: number) {
  return metric.unit === 'seat_minutes' ? `${value.toLocaleString('zh-CN')} 座位分钟`
    : metric.key === 'floor_imbalance' ? `${Number((value * 100).toFixed(1))} 个百分点` : percent.format(value)
}

const columnLabels: Record<string, string> = {
  date: '日期', zone_id: '区域', booked_minutes: '预约时长（座·分钟）', used_minutes: '实际使用（座·分钟）',
  capacity_minutes: '开放容量（座·分钟）', utilization: '利用率', no_show_minutes: '爽约预约时长（座·分钟）',
  cancelled_minutes: '取消预约时长（座·分钟）', waste_seat_minutes: '空置损失（座·分钟）', violation_count: '违规次数',
}
function Report({ filters, zones }: { filters: Record<string, string>; zones: components['schemas']['Zone'][] }) {
  const [key, setKey] = useState<ReportKey>('utilization')
  const [revision, setRevision] = useState(0)
  const [notice, setNotice] = useState('')
  const download = useWrite()
  const load = useCallback((signal: AbortSignal) => apiGet('/admin/reports/{report_key}', {
    ...authOptions(signal), pathParams: { report_key: key }, query: { ...filters, format: 'json', group_by: 'day' },
  }), [filters, key])
  const report = useQuery(load, revision)
  const rows = !report.loading && 'data' in report ? report.data.rows : []
  const columns = Object.keys(columnLabels).filter((key) => rows.some((row) => Object.hasOwn(row, key)))
  const labels = 'data' in report ? { ...columnLabels, ...report.data.column_labels } : columnLabels
  async function exportCsv() {
    const csv = await download.run((_, signal) => apiGetReportCsv(key, { ...authOptions(signal), query: { ...filters, group_by: 'day' } }))
    if (!csv) return
    const url = URL.createObjectURL(csv)
    try {
      const link = document.createElement('a')
      link.href = url
      link.download = `seatwise-${key}.csv`
      document.body.appendChild(link)
      try { link.click() } finally { link.remove() }
      setNotice(`${reportLabels[key]} CSV 已发起下载。`)
    } finally {
      // A browser may not start consuming the object URL until after the click has returned.
      window.setTimeout(() => URL.revokeObjectURL(url), 0)
    }
  }
  return <section className="sw-card">
    <h3 className="font-semibold text-heading">报表预览与导出（按日）</h3>
    <div className="flex flex-wrap items-end gap-2">
      <label className="sw-field">报表类型<select value={key} disabled={download.pending} onChange={(event) => {
        const value = event.target.value
        if (Object.hasOwn(reportLabels, value)) { setKey(value as ReportKey); setNotice(''); download.edited() }
      }}>{Object.entries(reportLabels).map(([value, name]) => <option key={value} value={value}>{name}</option>)}</select></label>
      <button className="sw-primary" type="button" disabled={download.pending} onClick={exportCsv}>{download.pending ? '下载中…' : '下载 CSV'}</button>
    </div>
    {notice && <p role="status">{notice}</p>}
    <RequestError error={download.error} />
    {report.loading ? <p role="status">正在读取报表预览…</p> : 'error' in report ? <RequestError error={report.error} retry={() => setRevision((value) => value + 1)} /> :
      columns.length === 0 ? <p>所选日期暂无统计记录。</p> : <div className="max-w-full overflow-x-auto" tabIndex={0} role="region" aria-label="报表数据表">
        <table className="w-full text-left text-sm"><caption className="sr-only">{reportLabels[key]}报表</caption>
          <thead><tr>{columns.map((column) => <th scope="col" className="border-b border-line p-2" key={column}>{labels[column]}</th>)}</tr></thead>
          <tbody>{rows.map((row, index) => <tr key={index}>{columns.map((column) => {
            const value = Object.hasOwn(row, column) ? row[column] : undefined
            return <td key={column} className="border-b border-line p-2">{value == null ? '—' : column === 'zone_id' ? zones.find((zone) => zone.id === value)?.name ?? '未命名区域'
              : column === 'utilization' && typeof value === 'number' ? percent.format(value)
                : typeof value === 'number' ? value.toLocaleString('zh-CN') : String(value)}</td>
          })}</tr>)}</tbody>
        </table>
      </div>}
  </section>
}

export default function OverviewPage() {
  const [filters, setFilters] = useState<Record<string, string>>({})
  const [revision, setRevision] = useState(0)
  const [validation, setValidation] = useState('')
  const zones = useQuery(loadZones, revision)
  const load = useCallback((signal: AbortSignal) => apiGet('/admin/overview', { ...authOptions(signal), query: filters }), [filters])
  const result = useQuery(load, revision)
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const values = new FormData(event.currentTarget)
    const from = String(values.get('from'))
    const to = String(values.get('to'))
    if (from && to && from > to) return setValidation('结束日期不能早于开始日期。')
    setValidation('')
    setFilters(Object.fromEntries(['zone_id', 'from', 'to'].flatMap((item) => {
      const value = values.get(item)
      return typeof value === 'string' && value ? [[item, item === 'to' ? shiftDate(value, 1) : value]] : []
    })))
  }
  return <section className="space-y-3">
    <h2 className="sw-title">运营看板</h2>
    <form className="sw-card" onSubmit={submit} onChange={() => setValidation('')}>
      <div className="grid gap-2 sm:grid-cols-3">
        <label className="sw-field">统计区域<select name="zone_id"><option value="">所有区域</option>{!zones.loading && 'data' in zones && zones.data.items.map((zone) => <option key={zone.id} value={zone.id}>{zone.name}</option>)}</select></label>
        <label className="sw-field">开始日期<input name="from" type="date" /></label>
        <label className="sw-field">结束日期<input name="to" type="date" /></label>
      </div>
      {zones.loading ? <p role="status">正在读取筛选区域…</p> : 'error' in zones && <RequestError error={zones.error} retry={() => setRevision((value) => value + 1)} />}
      <button className="sw-primary">应用筛选</button>
      {validation && <p className="sw-error" role="alert">{validation}</p>}
    </form>
    {result.loading ? <p role="status">正在读取看板…</p> : 'error' in result ?
      <RequestError error={result.error} retry={() => setRevision((value) => value + 1)} /> : <>
        <p className="sw-muted text-sm">{result.data.window.from} 至 {shiftDate(result.data.window.to, -1)}</p>
        {!result.data.metrics.length && <p>当前条件没有可展示的汇总指标。</p>}
        <ul className="grid gap-2 sm:grid-cols-2">{result.data.metrics.map((metric) => <li className="sw-card" key={metric.key}>
          <h3 className="font-semibold text-heading">{metricLabels[metric.key] ?? metric.key}</h3>
          <p className="text-xl text-heading">{metricValue(metric, metric.value)}</p>
          <details className="text-xs sw-muted"><summary>统计详情</summary><p className="flex flex-wrap gap-x-3">
            <span>有记录的日期：{percent.format(metric.coverage)}</span>
            {metric.baseline != null && <span>基线：{metricValue(metric, metric.baseline)}</span>}
          </p></details>
        </li>)}</ul>
      </>}
    <Report key={JSON.stringify(filters)} filters={filters} zones={'data' in zones ? zones.data.items : []} />
  </section>
}
