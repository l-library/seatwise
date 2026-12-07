import { demoEnabled } from '../api/demo'

export default function DemoBanner() {
  return demoEnabled() && <p className="mb-4 rounded-lg border border-amber-400 bg-amber-100 px-3 py-2 font-semibold text-amber-950" role="status">演示/mock，未真实联调</p>
}
