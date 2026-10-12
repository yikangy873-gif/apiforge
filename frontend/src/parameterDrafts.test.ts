import { expect, it } from 'vitest'
import { removeRowDrafts } from './parameterDrafts'
it('removes deleted-row drafts/errors and preserves subsequent row ownership', () => {
  expect(removeRowDrafts({ '0:defaultValue': 'bad', '1:exampleValue': 'second', '2:defaultValue': 'third' }, 0)).toEqual({ '0:exampleValue': 'second', '1:defaultValue': 'third' })
  expect(removeRowDrafts({ '0:defaultValue': 'bad' }, 0)).toEqual({})
})
