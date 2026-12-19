import {
  Card,
  CardBody,
  CardFooter,
  CardHeader,
  CircularProgress
} from '@/components/ui/Display.tsx'
import { Button } from '@/components/ui/Button.tsx'
import React, { PropsWithChildren, useEffect, useState } from 'react'
import { centerSection } from '@/styles/primitives.ts'
import { useTranslation } from 'react-i18next'
import { AccountDto } from '@/types/account/AccountDto.ts'

import AccountApi from '@/api/AccountApi.ts'
import { Empty } from '@/components/Empty.tsx'
import { Attribute, AttributeList } from '@/components/AttributeList.tsx'
import { TFunction } from 'i18next'
import { FaEdit, FaKey } from 'react-icons/fa'
import { GithubLink } from '@/components/account/GithubLink.tsx'
import { AccountDeleteButton } from '@/components/account/AccountDeleteButton.tsx'
import { Link } from 'react-router-dom'
import { getRoutePath, RouteId } from '@/config/RouteTree.tsx'
import { formatDate } from '@/helpers/DateHelper.ts'
import { PageTitle, SectionTitle } from '@/components/ui/Layout.tsx'

function getPersonalDataAttributes(t: TFunction, account: AccountDto): Attribute[] {
  return [
    {
      name: t('fields.firstName'),
      value: account.firstName
    },
    {
      name: t('fields.lastName'),
      value: account.lastName
    },
    {
      name: t('fields.email'),
      value: account.email
    },
    {
      name: t('fields.phone'),
      value: account.phone
    },
    {
      name: t('fields.birthday'),
      value: formatDate(account.birthday)
    }
  ]
}

function getAddressAttributes(t: TFunction, account: AccountDto): Attribute[] {
  return [
    {
      name: t('fields.street'),
      value: account.street
    },
    {
      name: t('fields.houseNumber'),
      value: account.houseNumber ?? '―'
    },
    {
      name: t('fields.postcode'),
      value: account.postcode
    },
    {
      name: t('fields.city'),
      value: account.city
    },
    {
      name: t('fields.country'),
      value: account.country
    }
  ]
}

function getSecurityAttributes(t: TFunction, account: AccountDto): Attribute[] {
  const authTypes: string[] = []
  if (account.hasPassword) {
    authTypes.push(t('account.security.userPw'))
  }
  if (account.oauthIntegrations.length > 0) {
    authTypes.push(t('account.security.oauthMethod'))
  }
  const attributes: Attribute[] = [
    {
      name: t('account.security.authType'),
      value: authTypes.join(', ')
    }
  ]
  if (account.oauthIntegrations.length > 0) {
    attributes.push({
      name: t('account.security.oauth'),
      value: account.oauthIntegrations
        .map((integration) => integration.provider)
        .map((provider) => (provider === 'GITHUB' ? 'GitHub' : provider))
        .join(', ')
    })
  }
  return attributes
}

type AccountTileProps = PropsWithChildren & {
  title: string
  action?: React.ReactNode
}

function AccountTile(props: AccountTileProps): React.ReactNode {
  const { title, action, children } = props
  return (
    <Card className="w-full p-3 md:p-5 lg:p-10">
      <CardHeader>
        <SectionTitle>{title}</SectionTitle>
      </CardHeader>
      <CardBody>{children}</CardBody>
      {action && <CardFooter>{action}</CardFooter>}
    </Card>
  )
}

export function AccountPage(): React.ReactNode {
  const { t, i18n } = useTranslation()
  const [isLoading, setIsLoading] = useState<boolean>(true)
  const [account, setAccount] = useState<AccountDto>()

  useEffect(() => {
    async function loadAccount() {
      try {
        const result = await AccountApi.getAccount(i18n.language)
        setAccount(result)
      } finally {
        setIsLoading(false)
      }
    }
    void loadAccount()
  }, [])

  const content = account ? (
    <>
      <PageTitle>{t('account.title')}</PageTitle>
      <Button
        className="self-end"
        variant="primary"
        as={Link}
        to={getRoutePath(RouteId.EditAccount)}
      >
        <FaEdit />
        {t('account.edit.title')}
      </Button>
      <div className="grid grid-cols-1 md:grid-cols-2 gap-5 w-full">
        <AccountTile title={t('account.personalData')}>
          <AttributeList attributes={getPersonalDataAttributes(t, account)} />
        </AccountTile>
        <AccountTile title={t('account.address')}>
          <AttributeList attributes={getAddressAttributes(t, account)} />
        </AccountTile>
        <AccountTile
          title={t('account.security.title')}
          action={
            account.hasPassword && (
              <Button
                className="self-start whitespace-nowrap"
                variant="primary"
                as={Link}
                to={getRoutePath(RouteId.ChangePassword)}
              >
                <FaKey />
                {t('account.edit.changePassword')}
              </Button>
            )
          }
        >
          <div className="space-y-4">
            <AttributeList attributes={getSecurityAttributes(t, account)} />
            <GithubLink linked={account.oauthIntegrations.some(({ provider }) => provider === 'GITHUB')} />
          </div>
        </AccountTile>
        <AccountTile title={t('account.accountMgmt.title')} action={<AccountDeleteButton />} />
      </div>
    </>
  ) : (
    <Empty headline={t('account.loadingError.title')} title={t('account.loadingError.text')} />
  )

  return <section className={centerSection()}>{isLoading ? <CircularProgress /> : content}</section>
}
