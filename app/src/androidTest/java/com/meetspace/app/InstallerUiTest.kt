package com.meetspace.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.semantics.SemanticsProperties
import com.meetspace.app.ui.InstallerUi
import com.meetspace.core.designsystem.MeetSpaceTheme
import com.meetspace.core.model.*
import com.meetspace.core.ssh.installPhases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class InstallerUiTest {
    @get:Rule val compose = createComposeRule()
    private val editor = FormEditorWindow()
    private val endpoint=SshEndpoint("vps.example.com",22,"root")
    private val plan=InstallPlan("{}","a".repeat(64),"v0.4.0-source.test","b".repeat(40),InstallOptions("meet.example.com","8.8.8.8","owner@example.com"),"arm64",true,2000000000)
    private val ticket=InstallTicket(endpoint,plan,"6f0f7f66-ea40-406e-a582-98bb9df557ca")
    private fun render(state:InstallerUiState,apply:(Boolean,Boolean,Boolean)->Unit={_,_,_->},detach:()->Unit={},control:(String)->Unit={},
        onConnect:(String)->Unit={},onCreateAccount:((String)->Unit)?=null,onAuthenticate:(InstallOptions,String,Boolean)->Unit={_,_,_->}) {
        compose.setContent { editor.Observe(); MeetSpaceTheme { InstallerUi(state,{}, onAuthenticate,{ a,b,c,_,_ -> apply(a,b,c) },control,detach,{}, onConnect,
            onCreateAccount=onCreateAccount) } }
    }
    @Test fun planDoesNotRequireOrPromptForACertificateEmail() {
        var submitted:InstallOptions?=null;var password="";var useKey=true
        render(InstallerUiState(active=true,screen=InstallScreen.ACCESS,endpoint=endpoint,
            options=plan.options.copy(domain="",publicIpv4="",acmeEmail="")),onAuthenticate={options,secret,key -> submitted=options;password=secret;useKey=key})
        compose.onNodeWithTag("install-email").assertDoesNotExist()
        compose.onNodeWithText("Email для сертификата",ignoreCase=true).assertDoesNotExist()
        compose.onNodeWithTag("install-acme-email").assertDoesNotExist()
        compose.onNodeWithTag("install-domain").performScrollTo().performTextInput("meet.example.com")
        compose.onNodeWithTag("install-ip").performScrollTo().performTextInput("8.8.8.8")
        compose.onNodeWithTag("install-password").performScrollTo().performTextInput("test-only")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(InstallOptions("meet.example.com","8.8.8.8","", admin = InstallAdminOptions()),submitted)
            assertEquals("test-only",password);assertFalse(useKey)
        }
    }
    @Test fun imageModeAlwaysUsesLatestWithoutEditableReleaseEvenWithStaleOptions() {
        var submitted: InstallOptions? = null
        render(InstallerUiState(active = true, screen = InstallScreen.ACCESS, endpoint = endpoint,
            options = plan.options.copy(imageMode = InstallImageMode.IMAGES, imageRelease = "v0.4.0-prebuilt.test.1"), needsAccess = false),
            onAuthenticate = { options, _, _ -> submitted = options })
        compose.onNodeWithTag("install-mode-images").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("install-image-release").assertDoesNotExist()
        compose.onNodeWithTag("install-image-latest").performScrollTo().assertTextContains("выбирается автоматически", substring = true)
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).performClick()
        compose.runOnIdle {
            assertEquals(InstallImageMode.IMAGES, submitted?.imageMode)
            assertEquals("latest", submitted?.imageRelease)
        }
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-mode-source")).performClick().assertIsSelected()
        compose.onNodeWithTag("install-image-release").assertDoesNotExist()
        compose.onNodeWithTag("install-image-latest").assertDoesNotExist()
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).performClick()
        compose.runOnIdle { assertEquals(InstallImageMode.SOURCE, submitted?.imageMode) }
    }
    @Test fun imagesPlanDisplaysArchiveAndDoesNotPromiseCompilation() {
        val images = plan.copy(options = plan.options.copy(imageMode = InstallImageMode.IMAGES),
            imageArchiveSha256 = "c".repeat(64), imageArchiveBytes = 750L * 1024 * 1024)
        render(InstallerUiState(active = true, screen = InstallScreen.PLAN, endpoint = endpoint, plan = images, needsAccess = false))
        compose.onNodeWithTag("install-image-mode").performScrollTo().assertTextEquals("Способ", "Готовые образы")
        compose.onNodeWithTag("install-image-size").performScrollTo().assertTextEquals("Пакет", "750 МиБ")
        compose.onNodeWithText("собрать 7 образов", substring = true).assertDoesNotExist()
    }
    @Test fun accessShowsSupportedUbuntuAndMinimumAndRecommendedResources() {
        render(InstallerUiState(active=true,screen=InstallScreen.ACCESS,endpoint=endpoint,options=plan.options))
        compose.onNodeWithTag("install-requirements").performScrollTo()
            .assertTextContains("Ubuntu 22.04 или 24.04 LTS, amd64 или arm64",substring=true)
            .assertTextContains("Минимум: 2 CPU, 4 ГБ RAM и около 20 ГБ свободного диска (18 ГиБ)",substring=true)
            .assertTextContains("Рекомендуется: 4 CPU, 8 ГБ RAM и 30 ГиБ свободно",substring=true)
        compose.onNodeWithText("Для параллельных встреч и записи выбирайте рекомендуемую конфигурацию",substring=true).assertExists()
    }
    @Test fun smtpAccessCollectsOnlyPublicOptions() {
        var submitted:InstallOptions?=null
        render(InstallerUiState(active=true,screen=InstallScreen.ACCESS,endpoint=endpoint,options=plan.options,needsAccess=false),
            onAuthenticate={options,_,_->submitted=options})
        compose.onNodeWithTag("install-smtp-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("install-plan").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-smtp-host").performScrollTo().performTextInput("smtp.example.com")
        compose.onNodeWithTag("install-smtp-from").performScrollTo().performTextInput("meet@example.com")
        compose.onNodeWithTag("install-smtp-username").performScrollTo().performTextInput("smtp-user")
        compose.onNodeWithTag("install-smtp-password").assertDoesNotExist()
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(InstallSmtpOptions("smtp.example.com",465,"meet@example.com","smtp-user","tls"),submitted?.smtp) }
    }
    @Test fun smtpPasswordIsRequiredAtApplyAndClearedAfterSubmission() {
        val smtpPlan=plan.copy(installDocker=false,options=plan.options.copy(smtp=InstallSmtpOptions("smtp.example.com",465,"meet@example.com","smtp-user","tls")))
        var submitted:String?=null
        compose.setContent { editor.Observe(); MeetSpaceTheme { InstallerUi(
            InstallerUiState(active=true,screen=InstallScreen.PLAN,endpoint=endpoint,plan=smtpPlan,needsAccess=false),
            {},{_,_,_->},{_,_,_,password,_->submitted=password},{},{},{},{}) } }
        compose.onNodeWithTag("install-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("install-acme-consent").performScrollTo().performClick()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-smtp-password").performScrollTo().performTextInput("smtp-test-only")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-apply")).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("smtp-test-only",submitted) }
        compose.onNodeWithTag("install-apply").assertIsNotEnabled()
    }
    @Test fun adminAccessNormalizesLoginAndRejectsConflictingPortWithoutSshPrompt() {
        var submitted: InstallOptions? = null
        render(InstallerUiState(active = true, screen = InstallScreen.ACCESS, endpoint = endpoint,
            options = plan.options, needsAccess = false),
            onAuthenticate = { options, _, _ -> submitted = options })
        compose.onNodeWithTag("install-password").assertDoesNotExist()
        compose.onNodeWithTag("install-admin-password").assertDoesNotExist()
        compose.onNodeWithTag("install-admin-enabled").assertDoesNotExist()
        compose.onNodeWithTag("install-admin-username").performScrollTo().assertTextContains("admin")
        compose.onNodeWithTag("install-admin-port").performScrollTo().assertTextContains("8081")
        compose.onNodeWithTag("install-admin-username").performScrollTo().performTextReplacement("Owner+Admin@example.com")
        compose.onNodeWithTag("install-admin-port").performScrollTo().performTextReplacement("8082")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).assertIsNotEnabled()
        compose.onNodeWithTag("install-admin-port").performScrollTo().performTextReplacement("9443")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(InstallAdminOptions("owner+admin@example.com", 9443), submitted?.admin) }
    }
    @Test fun adminPasswordNeedsMatchingConfirmationAndIsClearedAfterSubmit() {
        val adminPlan = plan.copy(installDocker = false, options = plan.options.copy(admin = InstallAdminOptions()))
        var submitted: String? = null
        compose.setContent { editor.Observe(); MeetSpaceTheme { InstallerUi(
            InstallerUiState(active = true, screen = InstallScreen.PLAN, endpoint = endpoint, plan = adminPlan, needsAccess = false),
            {}, { _, _, _ -> }, { _, _, _, _, password -> submitted = password }, {}, {}, {}, {}) } }
        compose.onNodeWithTag("install-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("install-acme-consent").performScrollTo().performClick()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-admin-password").performScrollTo().performTextInput("test-admin-password")
        compose.onNodeWithTag("install-admin-confirmation").performScrollTo().performTextInput("wrong-password")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-apply")).assertIsNotEnabled()
        compose.onNodeWithTag("install-admin-confirmation").performScrollTo().performTextReplacement("test-admin-password")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-apply")).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("test-admin-password", submitted) }
        compose.onNodeWithTag("install-apply").assertIsNotEnabled()
        compose.onNodeWithTag("install-admin-password").performScrollTo().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
    }
    @Test fun adminPasswordsDoNotSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        val adminPlan = plan.copy(installDocker = false, options = plan.options.copy(admin = InstallAdminOptions()))
        restoration.setContent { editor.Observe(); MeetSpaceTheme { InstallerUi(
            InstallerUiState(active = true, screen = InstallScreen.PLAN, endpoint = endpoint, plan = adminPlan, needsAccess = false),
            {}, { _, _, _ -> }, { _, _, _, _, _ -> }, {}, {}, {}, {}) } }
        compose.onNodeWithTag("install-admin-password").performScrollTo().performTextInput("test-admin-password")
        compose.onNodeWithTag("install-admin-confirmation").performScrollTo().performTextInput("test-admin-password")
        restoration.emulateSavedInstanceStateRestore()
        for (tag in listOf("install-admin-password", "install-admin-confirmation")) {
            compose.onNodeWithTag(tag).performScrollTo().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
        }
    }
    @Test fun completedAdminProvidesSeparateAddressAndLdapSetupGuidance() {
        val adminPlan = plan.copy(options = plan.options.copy(admin = InstallAdminOptions("owner", 9443)))
        val adminTicket = ticket.copy(plan = adminPlan)
        render(InstallerUiState(active = true, screen = InstallScreen.PROGRESS, endpoint = endpoint,
            plan = adminPlan, ticket = adminTicket, needsAccess = false,
            status = InstallStatus(ticket.jobId, "completed", "readiness", installPhases, emptyList(), null)))
        compose.onNodeWithTag("install-admin-url").performScrollTo().assertTextEquals("https://meet.example.com:9443")
        compose.onNodeWithText("LDAP / Active Directory настраивается", substring = true).assertExists()
        compose.onNodeWithTag("install-admin-open").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("install-admin-copy").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("install-admin-password").assertDoesNotExist()
    }
    @Test fun verifiedHostnameAccessReviewsOptionsWithoutRepeatingSshCredentials() {
        var submitted:InstallOptions?=null; var secret:String?=null; var useKey=true
        render(InstallerUiState(active=true,screen=InstallScreen.ACCESS,endpoint=endpoint,
            options=plan.options.copy(publicIpv4=""),needsAccess=false),onAuthenticate={options,password,key ->
            submitted=options;secret=password;useKey=key
        })
        compose.onNodeWithTag("install-password").assertDoesNotExist()
        compose.onNodeWithText("Пароль SSH").assertDoesNotExist()
        compose.onNodeWithTag("install-domain").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-ip").performScrollTo().performTextInput("8.8.8.8")
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-plan")).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(plan.options.copy(admin = InstallAdminOptions()),submitted)
            assertEquals("",secret);assertFalse(useKey)
        }
    }
    @Test fun compactPlanShowsMinimumAndCapacityGuidanceBeforeConfirmation() {
        val compactPlan=plan.copy(resourceProfile="compact-test")
        render(InstallerUiState(active=true,screen=InstallScreen.PLAN,endpoint=endpoint,plan=compactPlan,needsAccess=false))
        compose.onNodeWithTag("install-resource-profile").performScrollTo().assertTextEquals("Режим ресурсов", "Компактный")
        compose.onNodeWithTag("install-resource-guidance").assertTextContains("Для небольшой нагрузки",substring=true)
            .assertTextContains("2 CPU, 4 ГБ RAM и около 20 ГБ свободного диска (18 ГиБ)",substring=true)
            .assertTextContains("Параллельные встречи и запись",substring=true)
            .assertTextContains("4 CPU, 8 ГБ RAM и 30 ГиБ",substring=true)
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
    }
    @Test fun composeOnlyPlanRequestsPluginConsentAndReusesDocker() {
        assertPluginConsent(listOf("Compose"))
    }
    @Test fun buildxOnlyPlanRequestsPluginConsentAndReusesDocker() {
        assertPluginConsent(listOf("Buildx"))
    }
    @Test fun bothMissingDockerPluginsRequirePackageConsent() {
        assertPluginConsent(listOf("Compose","Buildx"))
    }
    private fun assertPluginConsent(plugins:List<String>) {
        val pluginPlan=plan.copy(resourceProfile="compact-test",installDockerPluginsOnly=true,missingDockerPlugins=plugins)
        val names=plugins.joinToString("/")
        var called=false
        render(InstallerUiState(active=true,screen=InstallScreen.PLAN,endpoint=endpoint,plan=pluginPlan,needsAccess=false),apply={_,_,_->called=true})
        compose.onNodeWithText("Установить недостающие компоненты Docker ($names); использовать установленный Docker").assertExists()
        compose.onNodeWithText("Разрешаю установить недостающие компоненты Docker ($names) из официального репозитория").assertExists()
        compose.onNodeWithTag("install-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("install-acme-consent").performScrollTo().performClick()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-docker-consent").performScrollTo().performClick()
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-apply")).assertIsEnabled().performClick()
        org.junit.Assert.assertTrue(called)
    }
    @Test fun eachConsentIsRequiredBeforeMutation() {
        var called=false
        render(InstallerUiState(active=true,screen=InstallScreen.PLAN,endpoint=endpoint,plan=plan,needsAccess=false),apply={_,_,_->called=true})
        compose.onNodeWithTag("install-resource-profile").assertTextEquals("Режим ресурсов", "Стандартный")
        compose.onNodeWithTag("install-resource-guidance").assertDoesNotExist()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("install-docker-consent").performScrollTo().performClick()
        compose.onNodeWithTag("install-apply").performScrollTo().assertIsNotEnabled();assertFalse(called)
        compose.onNodeWithText("Принимаю условия Let's Encrypt").assertExists()
        compose.onNodeWithText("email будет передан",substring=true).assertDoesNotExist()
        compose.onNodeWithTag("install-acme-consent").performScrollTo().performClick()
        compose.settleFormEditorForClick(editor, compose.onNodeWithTag("install-apply")).assertIsEnabled().performClick()
        org.junit.Assert.assertTrue(called)
    }
    @Test fun detachAndServerCancellationAreDifferentActions() {
        var detached=0;var action=""
        render(InstallerUiState(active=true,screen=InstallScreen.PROGRESS,endpoint=endpoint,plan=plan,ticket=ticket,needsAccess=false,
            status=InstallStatus(ticket.jobId,"running","images",listOf("docker","source"),emptyList(),null)),detach={detached++},control={action=it})
        compose.onNodeWithTag("install-detach").assertDoesNotExist()
        compose.onNodeWithText("Закрыть наблюдение").assertDoesNotExist()
        androidx.test.uiautomator.UiDevice.getInstance(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()).pressBack()
        compose.runOnIdle { assertEquals(1,detached);assertEquals("",action) }
        compose.onNodeWithTag("install-cancel").performScrollTo().performClick();assertEquals("cancel",action)
    }
    @Test fun unknownStateNeverShowsSuccessOrConnect() {
        render(InstallerUiState(active=true,screen=InstallScreen.PROGRESS,endpoint=endpoint,plan=plan,ticket=ticket,needsAccess=true))
        compose.onNodeWithTag("install-connect").assertDoesNotExist()
        compose.onNodeWithTag("install-reconnect").performScrollTo().assertIsEnabled()
    }
    @Test fun completedShowsHttpsConnectionOnlyAfterAllPhases() {
        render(InstallerUiState(active=true,screen=InstallScreen.PROGRESS,endpoint=endpoint,plan=plan,ticket=ticket,
            status=InstallStatus(ticket.jobId,"completed","readiness",installPhases,emptyList(),null)))
        compose.onNodeWithTag("install-connect").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("install-resume").assertDoesNotExist();compose.onNodeWithTag("install-cancel").assertDoesNotExist()
    }
    @Test fun separateHttpsPlanShowsOccupantPublicUrlAndExternalChallengeRoute() {
        val separate = plan.copy(httpsPort = 8444, owner443 = "Docker · edge", httpMode = "external")
        render(InstallerUiState(active = true, screen = InstallScreen.PLAN, endpoint = endpoint, plan = separate))
        compose.onNodeWithTag("install-public-url").performScrollTo().assertTextContains("https://meet.example.com:8444")
        compose.onNodeWithTag("install-https-owner").performScrollTo().assertTextContains("Docker · edge")
        compose.onNodeWithTag("install-https-port").performScrollTo()
            .assert(hasAnyDescendant(hasText("TCP 8444", substring = true)))
        compose.onNodeWithTag("install-acme-route").performScrollTo()
            .assertTextContains("/var/lib/meetspace-acme/meet.example.com/.well-known/acme-challenge/")
    }

    @Test fun recoveredTicketUsesAlternateHttpsPortForLoginAndRegistration() {
        val saved = ticket.copy(plan = plan.copy(httpsPort = 8443, owner443 = "caddy"))
        var registration: String? = null
        var login: String? = null
        render(InstallerUiState(active = true, screen = InstallScreen.PROGRESS, endpoint = endpoint, ticket = saved,
            status = InstallStatus(saved.jobId, "completed", "readiness", installPhases, emptyList(), null)),
            onConnect = { login = it }, onCreateAccount = { registration = it })
        compose.onNodeWithTag("install-ready-url").performScrollTo().assertTextEquals("https://meet.example.com:8443")
        compose.onNodeWithTag("install-register").performScrollTo().performClick()
        compose.onNodeWithTag("install-login").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("https://meet.example.com:8443", registration)
            assertEquals(registration, login)
        }
    }

    @Test fun completedOffersAccountCreationAndLoginUsingTheVerifiedInstallationDomain() {
        var registrationOrigin:String?=null;var loginOrigin:String?=null
        render(InstallerUiState(active=true,screen=InstallScreen.PROGRESS,endpoint=endpoint,plan=plan,ticket=ticket,
            status=InstallStatus(ticket.jobId,"completed","readiness",installPhases,emptyList(),null)),
            onConnect={loginOrigin=it},onCreateAccount={registrationOrigin=it})
        compose.onNodeWithTag("install-connect").assertDoesNotExist()
        compose.onNodeWithTag("install-register").performScrollTo().assertTextContains("Создать аккаунт").performClick()
        compose.runOnIdle { assertEquals("https://meet.example.com",registrationOrigin);assertEquals(null,loginOrigin) }
        compose.onNodeWithTag("install-login").performScrollTo().assertTextContains("Войти").performClick()
        compose.runOnIdle { assertEquals("https://meet.example.com",loginOrigin) }
    }
}
