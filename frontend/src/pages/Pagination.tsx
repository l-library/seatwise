export default function Pagination({ page, size, total, change }: {
  page: number; size: number; total: number; change: (page: number) => void
}) {
  if (total <= size && page === 0) return null
  return <nav aria-label="分页" className="sw-pagination">
    <button className="sw-button" type="button" disabled={page === 0} onClick={() => change(page - 1)}>上一页</button>
    <span className="flex flex-wrap items-center justify-center gap-x-3">
      <span>第 {page + 1} 页</span>
      <span className="sw-muted">共 {total} 条</span>
    </span>
    <button className="sw-button" type="button" disabled={(page + 1) * size >= total} onClick={() => change(page + 1)}>下一页</button>
  </nav>
}
