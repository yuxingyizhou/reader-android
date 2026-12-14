package top.yuxingyizhou.reader

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class ServerTest {
    @Test fun isolatedDockerLogin() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val password = args.getString("fixturePassword")
        org.junit.Assume.assumeTrue(password != null)
        val server = discover("http://10.0.2.2:17849")
        val api = ReaderApi(server = server)
        api.signIn("admin@outlook.com", checkNotNull(password))
        val account = checkNotNull(api.session())
        assertEquals("admin@outlook.com", account.email)
        assertTrue(api.cookies().isNotEmpty())
        assertTrue(api.shelf(account.id, 1).items.isEmpty())
        assertTrue(api.recentReading().isEmpty())
        api.readingDays()
        assertEquals(0, (api.json("/api/series") as org.json.JSONObject).getJSONArray("items").length())
        api.signOut()
        assertNull(api.session())
    }

    @Test fun strictOriginsAndSeparateInstances() {
        assertEquals("https://reader.example", canonicalServer("Reader.Example/"))
        assertEquals("http://192.168.1.2:17840", canonicalServer("http://192.168.1.2:17840"))
        assertEquals("http://8.8.8.8:8000", canonicalServer("http://8.8.8.8:8000"))
        for (bad in listOf("http://reader.example:80", "https://user@host", "https://host/path",
            "http://192.168.1.1:0", "http://01.2.3.4:80", "http://999.1.2.3:81", "https://host?token=x")) {
            assertTrue(bad, runCatching { canonicalServer(bad) }.isFailure)
        }
        val a = Server("https://reader.example", "a")
        assertNotEquals(a.owner("u"), a.copy(instance = "b").owner("u"))
        assertNotEquals(a.owner("u"), a.copy(origin = "https://other.example").owner("u"))
    }

    @Test fun cookiesNeverCrossPortsSchemesOrHosts() {
        val origin = "http://192.168.0.2:17840".toHttpUrl()
        val jar = AccountCookies(emptyList(), origin)
        val cookie = Cookie.Builder().name("session").value("abc").httpOnly().hostOnlyDomain(origin.host).build()
        jar.saveFromResponse(origin, listOf(cookie))
        assertEquals(listOf(cookie), jar.loadForRequest(origin))
        assertTrue(jar.loadForRequest(origin.newBuilder().port(81).build()).isEmpty())
        assertTrue(jar.loadForRequest(origin.newBuilder().host("192.168.0.3").build()).isEmpty())
        val tls = origin.newBuilder().scheme("https").build()
        assertTrue(jar.loadForRequest(tls).isEmpty())
        val secure = AccountCookies(emptyList(), tls)
        secure.saveFromResponse(tls, listOf(cookie))
        assertTrue(secure.snapshot().isEmpty())
    }
}
