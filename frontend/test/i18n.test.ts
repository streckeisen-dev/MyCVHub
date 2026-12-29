import { expect, it, vi } from 'vitest'
import i18n from 'i18next'
import '@/config/i18n.ts'

// Keep the application configuration without requiring generated catalogs.
vi.mock('i18next-http-backend', () => {
  const messages: Record<string, string> = {
    en: 'Example of {{styleName}} CV design',
    de: 'Beispiel des {{styleName}} Lebenslauf-Designs'
  }
  return {
    default: {
      type: 'backend',
      read(language: string, namespace: string) {
        return namespace === 'translation' && messages[language] ? { cv: { imageAlt: messages[language] } } : {}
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
