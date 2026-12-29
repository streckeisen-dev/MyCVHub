import { expect, it, vi } from 'vitest'
import i18n from 'i18next'
import '@/config/i18n.ts'

// Use the application's i18next configuration with the generated catalogs offline.
vi.mock('i18next-http-backend', async () => {
  const { readFileSync } = await import('node:fs')
  return {
    default: {
      type: 'backend',
      read(language: string, namespace: string) {
        return JSON.parse(readFileSync(`public/locales/${language}/${namespace}.json`, 'utf8'))
      }
    }
  }
})

it.each([
  ['en', 'Example of A/B &amp; &lt;C&gt; CV design'],
  ['de', 'Beispiel des A/B &amp; &lt;C&gt; Lebenslauf-Designs']
])('preserves slashes and escapes markup in %s CV style names', async (language, expected) => {
  await i18n.changeLanguage(language)
  expect(i18n.t('cv.imageAlt', { styleName: 'A/B & <C>' })).toBe(expected)
})
