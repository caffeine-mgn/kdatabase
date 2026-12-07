package pw.binom.db.pool

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Гонка в `onPooledClosed`: итерация по `waiters` без мьютекса.
 *
 * ## Дефект
 *
 * `onPooledClosed` (вызывается из НЕ-suspend `PooledConnection.close()`)
 * делал так:
 *
 *     waiters.forEach { it.deferred.complete(Handoff.Create) }
 *     waiters.clear()
 *
 * `waiters` — обычный `ArrayList`, который `acquire` меняет ПОД мьютексом.
 * Стоило двум потокам сойтись — `forEach` падал с
 * `ConcurrentModificationException`.
 *
 * ## Почему это убивало сервис навсегда
 *
 * Исключение вылетало из `onPooledClosed`, а его вызывает `c.close()` внутри
 * `finally` в `withConnection`. То есть **исключение вместо возврата
 * соединения**: `inUse` не уменьшался, `idle` оставался пустым. При
 * `maxConnections = 1` (SQLite) пул после этого навсегда в состоянии
 * `idle=0, inUse=1`, и каждый следующий запрос падает по таймауту.
 *
 * Наблюдено на стенде zanoza: 20 параллельных запросов к
 * `/api/agent/projects/1/tasks` → часть отвечает 200, остальные 500 через
 * 10 секунд, после чего сервис мёртв до рестарта.
 *
 * ## Что проверяется
 *
 * Не «нет исключения» (его можно и подавить), а **пул жив после всплеска на
 * одном соединении**. Именно это ломалось.
 */
class PoolWaiterRaceTest {

    private fun pool(
        max: Int = 1,
        timeoutMillis: Long = 250,
        factory: suspend () -> FakeConnection = { FakeConnection() },
    ) = ConnectionPoolImpl(
        config = PoolConfig(
            maxConnections = max,
            acquireTimeout = timeoutMillis.milliseconds,
            pingQuery = null,
        ),
        factory = factory,
    )

    /**
     * 🔴 Главный тест. Всплеск на ОДНОМ соединении: 30 клиентов.
     *
     * До правки здесь либо падало с `ConcurrentModificationException`, либо
     * пул зависал навсегда. После — часть клиентов вправе не уложиться в
     * таймаут, но пул обязан остаться работоспособным.
     */
    @Test
    fun `после всплеска на одном соединении пул жив`() = runTest {
        val p = pool(max = 1, timeoutMillis = 300)

        val jobs = (1..30).map {
            async {
                runCatching {
                    p.withConnection { conn ->
                        delay(2)
                        conn.executeUpdate("SELECT 1")
                    }
                }
            }
        }
        jobs.awaitAll()

        val after = runCatching {
            p.withConnection { conn -> conn.executeUpdate("SELECT 1") }
        }
        assertTrue(
            after.isSuccess,
            "пул мёртв после всплеска: ${after.exceptionOrNull()}. " +
                "Соединение потеряно в onPooledClosed — гонка по waiters.",
        )
    }

    /**
     * ⚠️ Многократный всплеск подряд: гонка вероятностная, одного прогона
     * может не хватить. Пять волн по 10 клиентов — уже устойчиво ловит.
     */
    @Test
    fun `пять волн подряд не теряют соединение`() = runTest {
        val p = pool(max = 1, timeoutMillis = 200)

        repeat(5) { wave ->
            val jobs = (1..10).map {
                async {
                    runCatching {
                        p.withConnection { conn ->
                            delay(1)
                            conn.executeUpdate("SELECT 1")
                        }
                    }
                }
            }
            jobs.awaitAll()

            val probe = runCatching {
                p.withConnection { conn -> conn.executeUpdate("SELECT 1") }
            }
            assertTrue(
                probe.isSuccess,
                "пул умер на волне ${wave + 1}: ${probe.exceptionOrNull()}",
            )
        }
    }

    /**
     * ⚠️ Возврат из `close()` не должен бросать исключение.
     *
     * `onPooledClosed` живёт в `finally` — исключение оттуда подменяет
     * исходное и ломает возврат ресурса. Проверяем прямо.
     */
    @Test
    fun `закрытие соединения не бросает при активных ожидающих`() = runTest {
        val p = pool(max = 1, timeoutMillis = 300)

        // Один держит, десять ждут — очередь непуста в момент возврата.
        val holder = async {
            runCatching {
                p.withConnection { conn ->
                    delay(30)
                    conn.executeUpdate("SELECT 1")
                }
            }
        }
        val waiters = (1..10).map {
            async {
                runCatching { p.withConnection { conn -> conn.executeUpdate("SELECT 1") } }
            }
        }

        holder.await()
        val results = waiters.awaitAll()
        // Ни одно падение не должно быть ConcurrentModificationException.
        for (r in results) {
            val e = r.exceptionOrNull()
            // ⚠️ Проверка по ТЕКСТУ, а не по типу: `java.util.*` недоступен в
            // native-целях (macOS), а тест обязан собираться везде.
            assertTrue(
                e == null || !e.toString().contains("ConcurrentModification"),
                "гонка по waiters воспроизвелась: $e",
            )
        }
    }
}
