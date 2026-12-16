package top.yuxingyizhou.reader

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

internal fun fakeTranslator(config: TranslationConfig, respond: (Request,String)->Pair<Int,String>): TranslationManager {
    val client=OkHttpClient.Builder().addInterceptor { chain ->
        val request=chain.request()
        val text=Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val (status,result)=respond(request,text)
        Response.Builder().request(request).code(status).protocol(Protocol.HTTP_1_1)
            .message("test").body(result.toResponseBody()).build()
    }.build()
    return TranslationManager(config,client)
}

internal fun googleResult(values: List<String>)=JSONObject().put("data",JSONObject().put("translations",
    JSONArray(values.map { JSONObject().put("translatedText",it) }))).toString()

class TranslationTest {
    private val google=TranslationConfig(Translator.GOOGLE,key="dummy-key")
    @Test fun providersAndMapping() = runBlocking {
        val input=linkedMapOf(3 to "Alpha",7 to "Beta")
        for(type in Translator.entries) {
            val c=when(type) {
                Translator.CUSTOM -> TranslationConfig(type,base="https://example.org/v1/",path="/v1/chat/completions",model="model")
                Translator.AZURE -> TranslationConfig(type,region="eastasia")
                else -> TranslationConfig(type)
            }.copy(key="dummy-key")
            val manager=fakeTranslator(c) { req,body ->
                val url=req.url.toString()
                val valid=when(type) {
                    Translator.GOOGLE -> url==type.base && req.header("X-Goog-Api-Key")==c.key &&
                        JSONObject(body).getJSONArray("q").getString(1)=="Beta" && JSONObject(body).getString("target")=="zh-CN"
                    Translator.AZURE -> url==type.base+"?api-version=3.0&to=zh-Hans" &&
                        req.header("Ocp-Apim-Subscription-Key")==c.key && req.header("Ocp-Apim-Subscription-Region")==c.region &&
                        JSONArray(body).getJSONObject(0).getString("Text")=="Alpha"
                    else -> url==(if(type==Translator.CUSTOM) "https://example.org/v1/chat/completions" else "https://api.deepseek.com/chat/completions") &&
                        req.header("Authorization")=="Bearer dummy-key" && JSONObject(body).getString("model")==c.model &&
                        JSONObject(body).getJSONArray("messages").getJSONObject(1).getString("content").contains("Beta")
                }
                val response=when(type) {
                    Translator.GOOGLE -> googleResult(listOf("甲","乙"))
                    Translator.AZURE -> """[{"translations":[{"text":"甲"}]},{"translations":[{"text":"乙"}]}]"""
                    else -> JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put(
                        "content","""[{"id":7,"text":"乙"},{"id":3,"text":"甲"}]""")))).toString()
                }
                (if(valid && c.key !in url && c.key !in body) 200 else 400) to response
            }
            assertEquals(mapOf(3 to "甲",7 to "乙"),manager.batch(input))
        }
        val full="https://example.org/v1/chat/completions"
        assertEquals(full,TranslationConfig(Translator.CUSTOM,key="k",base=full+"/",model="m").endpoint().toString())
        assertTrue(runCatching { TranslationConfig(Translator.DEEPSEEK,key="k",base="http://example.org").endpoint() }.isFailure)
    }

    @Test fun articleStructureAndBatches() = runBlocking {
        val html="""<h2>Heading</h2><p>Visit <a href="/test">the link</a> now</p>
            <img src="/image.png"><figcaption>Caption</figcaption><ul><li>Item</li></ul>
            <blockquote><p>Quote</p></blockquote><pre>privateCode()</pre><table><tr><td>Alpha</td><td>Beta</td></tr></table>
            <p>Contact name@example.org or https://example.org/secret <code>hidden()</code><math>formula</math></p>"""
        val original=RssArticle("a","Title","https://example.org",null,"",RssBody(true,html,false),null)
        val blocks=articleBlocks(original)
        val requests=mutableListOf<List<String>>()
        val manager=fakeTranslator(google) { _,data ->
            val q=JSONObject(data).getJSONArray("q")
            val batch=List(q.length()) { q.getString(it) }
            requests.add(batch)
            200 to googleResult(batch.map { "译"+it })
        }
        val result=manager.translate(original.title,blocks)
        assertEquals("译Title",result[-1])
        assertEquals("译Heading",result[0])
        assertEquals("译Visit the link now",result[1])
        assertTrue(blocks[2] is ArticleBlock.Picture && result[2]==null)
        assertEquals("译Caption",result[3])
        assertEquals("译Item",result[4])
        assertEquals("译Quote",result[5])
        assertNull(result[6])
        assertEquals("译Alpha │ 译Beta",result[7])
        assertEquals("https://example.org/test",(blocks[1] as ArticleBlock.Paragraph).spans.first { it.url!=null }.url)
        assertEquals(blocks,articleBlocks(original))
        val submitted=requests.flatten().joinToString()
        assertTrue(listOf("example.org","privateCode","hidden","formula").none { it in submitted })
        requests.clear()
        val long=List(80) { ArticleBlock.Paragraph(listOf(ArticleSpan("paragraph "+it))) }+
            ArticleBlock.Paragraph(listOf(ArticleSpan("word ".repeat(2000))))
        val translated=manager.translate("Title",long)
        assertTrue(requests.size>=5 && requests.all { it.size<=32 && it.sumOf(String::length)<=4000 })
        assertEquals("译paragraph 79",translated[79])
        assertEquals(2000,translated.getValue(80).split("word").size-1)
    }

    @Test fun rejectsInvalidResultsAndErrors() = runBlocking {
        for(status in listOf(401,403,429,500,200)) {
            val result=runCatching { fakeTranslator(google) { _,_-> status to googleResult(emptyList()) }.batch(mapOf(0 to "text")) }
            assertTrue(result.exceptionOrNull() is TranslationFailure)
        }
        val chat=OpenAICompatibleProvider(TranslationConfig(Translator.DEEPSEEK))
        val response=JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put(
            "content","""[{"id":1,"text":"甲"},{"id":1,"text":"乙"}]"""))))
        assertTrue(runCatching { chat.parse(response.toString(),listOf(1,2)) }.isFailure)
    }

    @Test fun protectedSettings() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val alias="test-"+UUID.randomUUID()
        val vault=TranslationVault(ctx,alias)
        try {
            val one=TranslationConfig(Translator.CUSTOM,base="https://example.org",key="private-test-value",model="a")
            val two=one.copy(id="two",name="second")
            vault.write(TranslationSettings().save(one).save(two))
            assertFalse(File(ctx.noBackupFilesDir,alias).readText().contains(one.key))
            val saved=TranslationVault(ctx,alias).read()
            assertEquals(two,saved.current)
            vault.write(saved.copy(selected=one.id))
            assertEquals(one,vault.read().current)
            vault.write(vault.read().remove(two.id).save(one.copy(model="b")))
            assertEquals("b",vault.read().services.single().model)
        } finally {
            vault.write(TranslationSettings())
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
