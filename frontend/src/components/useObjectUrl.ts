import { useEffect, useState } from 'react'

export function useObjectUrl(blob?: Blob) {
  const [value, setValue] = useState<{ blob: Blob; url: string }>()
  useEffect(() => {
    if (!blob) return
    const url = URL.createObjectURL(blob)
    // The URL is a browser resource; publish only once its effect-scoped cleanup exists.
    // oxlint-disable-next-line react/set-state-in-effect
    setValue({ blob, url })
    return () => URL.revokeObjectURL(url)
  }, [blob])
  return value?.blob === blob ? value?.url : undefined
}
