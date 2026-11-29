package com.happycola233.bilitools.data

import android.app.Application
import com.happycola233.bilitools.PaginationTestEnvironment
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaRepositoryShortLinkTest {
    private lateinit var env: PaginationTestEnvironment

    @Before fun setUp() { env = PaginationTestEnvironment() }

    @After fun tearDown() { env.cookies.clear() }

    /** 失效短码不会跳转，短链服务直接返回 200 与 `{"code":-404}`；应立即报错而不是反复请求同一地址。 */
    @Test fun expiredShortLinkFailsAfterSingleRequest() {
        env.respond = { """{"code":-404,"message":"啥都木有","ttl":1}""" }

        assertThrows(ExpiredShortLinkException::class.java) {
            runBlocking { env.media.parseInput("https://bili2233.cn/zzzzzzz", allowRaw = false) }
        }
        assertEquals(listOf("bili2233.cn"), env.requests.map { it.host })
    }
}
