/** Keep transient editor values attached to the same row after deletion. */
export function removeRowDrafts<T>(values: Record<string, T>, index: number): Record<string, T> {
  return Object.fromEntries(Object.entries(values).flatMap(([key, value]) => {
    const [row, ...suffix] = key.split(':')
    const number = Number(row)
    if (number === index) return []
    return [[`${number > index ? number - 1 : number}${suffix.length ? ':' + suffix.join(':') : ''}`, value]]
  }))
}
