describe('Language preferences', () => {
  beforeEach(() => {
    cy.viewport(1280, 900)
    cy.intercept('GET', '/api/auth/login/verify', { statusCode: 401 }).as('guest')
  })

  function visitInEnglish(path: string) {
    cy.visit(path, {
      onBeforeLoad(win) {
        win.localStorage.setItem('i18nextLng', 'en')
      }
    })
    cy.wait('@guest')
  }

  function switchLanguage(from: string, to: string) {
    cy.contains('button', from).click()
    cy.contains('[role="menuitem"]', to).click()
  }

  it('switches both ways without reloading the page', () => {
    visitInEnglish('/ui/')
    cy.document().then((original) => {
      switchLanguage('English', 'Deutsch')
      cy.contains('h1', 'Deine Karriere, organisiert').should('be.visible')
      cy.document().should('equal', original)
      switchLanguage('Deutsch', 'English')
      cy.contains('h1', 'Your Career Journey, Organized').should('be.visible')
      cy.document().should('equal', original)
    })
  })

  it('restores the guest language after a refresh', () => {
    visitInEnglish('/ui/')
    switchLanguage('English', 'Deutsch')
    cy.contains('h1', 'Deine Karriere, organisiert').should('be.visible')
    cy.reload()
    cy.wait('@guest')
    cy.contains('h1', 'Deine Karriere, organisiert').should('be.visible')
  })

  it('applies the saved account language over the guest language on login', () => {
    visitInEnglish('/ui/login')
    cy.contains('button', 'English').should('be.visible')
    cy.intercept('POST', '/api/auth/login', { statusCode: 204 }).as('login')
    cy.intercept('GET', '/api/auth/login/verify', {
      username: 'test-user', displayName: 'Test User', authLevel: 'VERIFIED',
      language: 'de', hasProfile: true, thumbnail: null
    }).as('account')
    cy.intercept('GET', '/api/dashboard', {
      isVerified: true,
      profile: { experienceCount: 0, educationCount: 0, projectCount: 0, skillCount: 0 },
      applications: []
    })
    cy.get('input[name="username"]').type('test-user')
    cy.get('input[name="password"]').type('test-password')
    cy.get('button[type="submit"]').click()
    cy.wait(['@login', '@account'])
    cy.contains('a[href="/ui/profile/edit"]', 'Profil bearbeiten').should('be.visible')
  })
})
