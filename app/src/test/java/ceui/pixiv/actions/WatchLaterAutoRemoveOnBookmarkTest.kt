package ceui.pixiv.actions

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Settings
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.services.ServicesProvider
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

/**
 * 「收藏即视为看完」：作品本来在「稍后再看」里，被收藏（点赞）时应该自动从那张表里摘掉。
 *
 * 行为挂在 [PixivActions.writeIllustBookmarkLocally] / [PixivActions.writeNovelBookmarkLocally]
 * 上（见 `PixivActions.dropFromWatchLater`），所以这里直接调这两个写方法，绕开收藏队列 ——
 * 队列只负责把请求发到服务端，跟本行为无关。
 *
 * 用内存 Room 承载 general_table，[EntityWrapper.awaitIdle] 等落库完成后再断言，避免和
 * 串行 IO 线程赛跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WatchLaterAutoRemoveOnBookmarkTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var wrapper: EntityWrapper

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        Shaft.sGson = Gson()
        Shaft.sSettings = Settings()

        wrapper = EntityWrapper(app)
        // 只提供 entityWrapper：publishReaction 走 AppEventBus.fromOrNull，那边用 runCatching 包着，
        // 代理对 getAppEventBus 抛错会被吞掉当成「没有事件总线」，正是纯单测该有的样子。
        val services = Proxy.newProxyInstance(
            ServicesProvider::class.java.classLoader,
            arrayOf(ServicesProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getEntityWrapper" -> wrapper
                else -> error("unexpected service call: ${method.name}")
            }
        } as ServicesProvider
        val wrapped = object : ContextWrapper(app), ServicesProvider by services {
            override fun getApplicationContext(): Context = this
        }
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", wrapped)
    }

    @After
    fun tearDown() {
        wrapper.closeForTest()
        AppDatabase.destroyInstance()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", null)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", null)
        if (db.isOpen) {
            db.close()
        }
    }

    @Test
    fun `收藏稍后再看里的插画_自动从稍后再看移除`() = runBlocking {
        val illustId = 61_001L
        wrapper.addToWatchLater(app, Illust(id = illustId))
        wrapper.awaitIdle()
        assertTrue("前置条件：作品应已在稍后再看里", wrapper.isInWatchLater(illustId))

        PixivActions.writeIllustBookmarkLocally(illustId, bookmark = true, illust = Illust(id = illustId))
        wrapper.awaitIdle()

        assertFalse("收藏后应已从稍后再看移除", wrapper.isInWatchLater(illustId))
    }

    @Test
    fun `收藏稍后再看里的小说_同样自动移除`() = runBlocking {
        val novelId = 61_002L
        wrapper.addNovelToWatchLater(app, Novel(id = novelId))
        wrapper.awaitIdle()
        assertTrue(wrapper.isNovelInWatchLater(novelId))

        PixivActions.writeNovelBookmarkLocally(novelId, bookmark = true, novel = Novel(id = novelId))
        wrapper.awaitIdle()

        assertFalse("收藏后应已从稍后再看移除", wrapper.isNovelInWatchLater(novelId))
    }

    @Test
    fun `关掉开关后_收藏不动稍后再看`() = runBlocking {
        Shaft.sSettings = Settings().apply { setAutoRemoveWatchLaterAfterStar(false) }
        val illustId = 61_003L
        wrapper.addToWatchLater(app, Illust(id = illustId))
        wrapper.awaitIdle()

        PixivActions.writeIllustBookmarkLocally(illustId, bookmark = true, illust = Illust(id = illustId))
        wrapper.awaitIdle()

        assertTrue("开关关掉后应保留原条目", wrapper.isInWatchLater(illustId))
    }

    @Test
    fun `不在稍后再看里的作品_收藏时不受影响`() = runBlocking {
        val illustId = 61_004L
        assertFalse(wrapper.isInWatchLater(illustId))

        PixivActions.writeIllustBookmarkLocally(illustId, bookmark = true, illust = Illust(id = illustId))
        wrapper.awaitIdle()

        assertFalse(wrapper.isInWatchLater(illustId))
    }
}
