export default function Pagination({ page, size, total, change }: {
  page: number; size: number; total: number; change: (page: number) => void
}) {
  if (total <= size && page === 0) return null
  return <nav aria-label="分页" className="flex flex-wrap items-center gap-2">
    <button className="sw-button" type="button" disabled={page === 0} onClick={() => change(page - 1)}>上一页</button>
    <span>第 {page + 1} 页 · 共 {total} 条</span>
    <button className="sw-button" type="button" disabled={(page + 1) * size >= total} onClick={() => change(page + 1)}>下一页</button>
  </nav>
}
