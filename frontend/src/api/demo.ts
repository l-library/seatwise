export const demoZoneStatus = { open: 'DEMO_OPEN', closed: 'DEMO_CLOSED' } as const

export function demoEnabled(): boolean {
  return import.meta.env.DEV && import.meta.env.VITE_SEATWISE_MOCK === 'true'
}
