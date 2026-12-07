import { CalendarDays, X } from 'lucide-react'
import { useId, useRef, useState } from 'react'
import { DayPicker } from 'react-day-picker'
import { zhCN } from 'react-day-picker/locale/zh-CN'
import { displayDate } from '../time'

export default function BookingDatePicker({ value, min, onChange }: {
  value: string; min: string; onChange: (value: string) => void
}) {
  const id = useId()
  const dialog = useRef<HTMLDialogElement>(null)
  const [open, setOpen] = useState(false)
  const today = new Date(`${min}T00:00:00+08:00`)
  const selected = new Date(`${value}T00:00:00+08:00`)

  return <div className="sw-field">
    <label htmlFor={`${id}-trigger`}>日期</label>
    <button id={`${id}-trigger`} type="button" className="sw-date-trigger" aria-haspopup="dialog" aria-expanded={open}
      aria-controls={`${id}-dialog`} onClick={() => { dialog.current?.showModal(); setOpen(true) }}>
      <span>{value}</span><CalendarDays aria-hidden="true" size={18} className="shrink-0 sw-muted" />
    </button>
    <dialog ref={dialog} id={`${id}-dialog`} className="sw-calendar-dialog" aria-labelledby={`${id}-title`}
      onClose={() => setOpen(false)} onClick={(event) => { if (event.target === event.currentTarget) dialog.current?.close() }}>
      <div className="space-y-4 p-4">
        <div className="flex items-center justify-between gap-2">
          <h3 id={`${id}-title`} className="text-base font-semibold text-heading">选择预约日期</h3>
          <button type="button" className="sw-button min-h-9 px-2" aria-label="关闭日历" onClick={() => dialog.current?.close()}><X aria-hidden="true" size={18} /></button>
        </div>
        {open && <DayPicker className="rdp-root sw-calendar" locale={zhCN} timeZone="Asia/Shanghai" mode="single" required autoFocus
          selected={selected < today ? undefined : selected} defaultMonth={selected < today ? today : selected} today={today} startMonth={today} disabled={{ before: today }}
          labels={{
            labelPrevious: () => '上个月', labelNext: () => '下个月',
            labelDayButton: (day, modifiers) => `${displayDate(day.toISOString())}${modifiers.today ? '，今天，可选' : ''}${modifiers.disabled ? '，不可选' : ''}${modifiers.selected ? '，已选' : ''}`,
          }}
          onSelect={(day) => { onChange(displayDate(day.toISOString())); dialog.current?.close() }} />}
      </div>
    </dialog>
  </div>
}
