import { act } from 'react'
import { createRoot, Root } from 'react-dom/client'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import AccountApi from '@/api/AccountApi.ts'
import { addErrorToast } from '@/helpers/ToastHelper.ts'
import { GithubLink } from './GithubLink.tsx'

vi.mock('@/api/AccountApi.ts', () => ({
  default: {
    startGithubLink: vi.fn(),
    previewGithubLink: vi.fn(),
    confirmGithubLink: vi.fn(),
    cancelGithubLink: vi.fn()
  }
}))

vi.mock('@/helpers/ToastHelper.ts', () => ({ addErrorToast: vi.fn() }))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, values?: { username: string }) => values?.username ?? key,
    i18n: { language: 'en' }
  })
}))

const confirmationId = 'test-confirmation'
let container: HTMLDivElement
let root: Root

function Search() {
  return <span data-testid="search">{useLocation().search}</span>
}

async function renderConfirmation() {
  await act(async () => {
    root.render(
      <MemoryRouter initialEntries={[`/account?githubLink=${confirmationId}&keep=1`]}>
        <GithubLink linked={false} />
        <Search />
      </MemoryRouter>
    )
  })
  expect(AccountApi.previewGithubLink).toHaveBeenCalledWith(confirmationId, 'en')
  expect(container.textContent).toContain('github-owner')
}

async function press(label: string) {
  const button = [...container.querySelectorAll('button')].find(element => element.textContent === label)
  expect(button).toBeDefined()
  await act(async () => { button?.click() })
}

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true)
  container = document.createElement('div')
  document.body.append(container)
  root = createRoot(container)
  vi.mocked(AccountApi.previewGithubLink).mockResolvedValue({ githubLogin: 'github-owner' })
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.resetAllMocks()
})

test('confirms the displayed GitHub identity only after the user presses confirm', async () => {
  const replace = vi.spyOn(globalThis.location, 'replace').mockImplementation(() => undefined)
  vi.mocked(AccountApi.confirmGithubLink).mockResolvedValue(undefined)
  await renderConfirmation()
  expect(AccountApi.confirmGithubLink).not.toHaveBeenCalled()

  await press('account.githubLink.confirm')

  expect(AccountApi.confirmGithubLink).toHaveBeenCalledWith(confirmationId, 'en')
  expect(replace).toHaveBeenCalledWith(globalThis.location.pathname)
  expect(AccountApi.cancelGithubLink).not.toHaveBeenCalled()
})

test('cancels on the server before clearing the confirmation from the URL', async () => {
  let complete!: () => void
  vi.mocked(AccountApi.cancelGithubLink).mockReturnValue(new Promise(resolve => { complete = resolve }))
  await renderConfirmation()

  await press('account.githubLink.cancel')

  expect(AccountApi.cancelGithubLink).toHaveBeenCalledWith(confirmationId, 'en')
  expect(container.querySelector('[data-testid="search"]')?.textContent).toContain('githubLink=')
  await act(async () => { complete() })
  expect(container.querySelector('[data-testid="search"]')?.textContent).toBe('?keep=1')
  expect(container.textContent).toContain('account.githubLink.start')
  expect(AccountApi.confirmGithubLink).not.toHaveBeenCalled()
})

test('keeps the confirmation visible for retry when cancellation fails', async () => {
  vi.mocked(AccountApi.cancelGithubLink).mockRejectedValue(new Error('Cancellation failed'))
  await renderConfirmation()

  await press('account.githubLink.cancel')

  expect(addErrorToast).toHaveBeenCalledWith('account.githubLink.cancelFailed')
  expect(container.querySelector('[data-testid="search"]')?.textContent).toContain('githubLink=')
  expect(container.textContent).toContain('account.githubLink.cancel')
})
