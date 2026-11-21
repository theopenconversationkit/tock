package ai.tock.bot.connector.whatsapp.cloud

import ai.tock.bot.engine.ConnectorController
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.security.HttpRequestFilter
import ai.tock.shared.sharedTestModule
import ai.tock.shared.tockInternalInjector
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertTrue

class WhatsAppConnectorCloudConnectorRoutesTest {
    @BeforeEach
    fun inject() {
        tockInternalInjector = KodeinInjector()
        tockInternalInjector.inject(Kodein { import(sharedTestModule) })
    }

    private fun connector(path: String) =
        WhatsAppConnectorCloudConnector(
            connectorId = path,
            phoneNumberId = "phone",
            whatsAppBusinessAccountId = "account",
            metaApplicationId = null,
            path = path,
            verifyToken = null,
            requestFilter = mockk<HttpRequestFilter>(relaxed = true),
            client = mockk(relaxed = true),
        )

    @Test
    fun `GIVEN a connector WHEN it registers its routes THEN the template creation is under its own path`() {
        val routes = connector("/whatsapp-a").routes(mockk<ConnectorController>(relaxed = true)).routes.map { it.method to it.path }

        assertTrue(HttpMethod.POST to "/whatsapp-a/create_template" in routes, routes.toString())
        // the deprecated path is kept for the existing callers
        assertTrue(HttpMethod.POST to "/create_template" in routes, routes.toString())
    }
}
