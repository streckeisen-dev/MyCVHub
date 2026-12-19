import { ReactNode, useEffect } from 'react'
import { Spinner } from '@heroui/react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { addErrorToast } from '@/helpers/ToastHelper.ts'
import { useTranslation } from 'react-i18next'
import { getRoutePath, RouteId } from '@/config/RouteTree.tsx'

export function OAuthFailurePage(): ReactNode {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const [params] = useSearchParams()

  useEffect(() => {
    addErrorToast(t(params.has('linkRequired') ? 'account.githubLink.required' : 'account.login.oauth.error'))
    navigate(getRoutePath(RouteId.Login))
  }, [navigate, params, t])

  return <Spinner />
}
