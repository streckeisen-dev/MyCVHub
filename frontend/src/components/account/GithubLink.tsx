import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import AccountApi from '@/api/AccountApi.ts'
import { Button } from '@/components/ui/Button.tsx'
import { addErrorToast } from '@/helpers/ToastHelper.ts'

export function GithubLink({ linked }: { readonly linked: boolean }) {
  const { t, i18n } = useTranslation()
  const [params, setParams] = useSearchParams()
  const confirmation = params.get('githubLink')
  const [preview, setPreview] = useState<{ id: string; githubLogin: string }>()
  const [busy, setBusy] = useState(false)
  const [previewFailed, setPreviewFailed] = useState<string>()

  useEffect(() => {
    if (!confirmation || confirmation === 'failed') return
    let active = true
    void AccountApi.previewGithubLink(confirmation, i18n.language)
      .then(({ githubLogin }) => {
        if (active) setPreview({ id: confirmation, githubLogin })
      })
      .catch(() => {
        if (active) setPreviewFailed(confirmation)
      })
    return () => { active = false }
  }, [confirmation, i18n.language])

  async function start() {
    setBusy(true)
    try {
      const { authorizationUrl } = await AccountApi.startGithubLink(i18n.language)
      globalThis.location.assign(authorizationUrl)
    } catch {
      addErrorToast(t('account.githubLink.unavailable'))
      setBusy(false)
    }
  }

  async function confirm(id: string) {
    setBusy(true)
    try {
      await AccountApi.confirmGithubLink(id, i18n.language)
      globalThis.location.replace(globalThis.location.pathname)
    } catch {
      addErrorToast(t('account.githubLink.unavailable'))
      setBusy(false)
    }
  }

  async function cancel(id: string) {
    setBusy(true)
    try {
      await AccountApi.cancelGithubLink(id, i18n.language)
      setParams(current => {
        const updated = new URLSearchParams(current)
        if (updated.get('githubLink') === id) updated.delete('githubLink')
        return updated
      }, { replace: true })
    } catch {
      addErrorToast(t('account.githubLink.cancelFailed'))
    } finally {
      setBusy(false)
    }
  }

  if (linked) return null

  if (confirmation && preview?.id === confirmation) {
    return (
      <div className="space-y-2">
        <p>{t('account.githubLink.review', { username: preview.githubLogin })}</p>
        <div className="flex gap-2">
          <Button variant="primary" isDisabled={busy} onPress={() => void confirm(confirmation)}>
            {t('account.githubLink.confirm')}
          </Button>
          <Button isDisabled={busy} onPress={() => void cancel(confirmation)}>
            {t('account.githubLink.cancel')}
          </Button>
        </div>
      </div>
    )
  }

  const failed = confirmation === 'failed' || (!!confirmation && previewFailed === confirmation)
  if (confirmation && !failed) {
    return <output>{t('account.githubLink.loading')}</output>
  }

  return (
    <div className="space-y-2">
      {failed && <p role="alert">{t('account.githubLink.unavailable')}</p>}
      <Button isDisabled={busy} onPress={() => void start()}>
        {t('account.githubLink.start')}
      </Button>
    </div>
  )
}
