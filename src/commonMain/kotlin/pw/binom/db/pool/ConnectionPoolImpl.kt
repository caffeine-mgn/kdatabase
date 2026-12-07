package pw.binom.db.pool

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import pw.binom.db.Connection
import pw.binom.db.ConnectionLostException
import pw.binom.db.SqlException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Настройки пула.
 *
 * Значения по умолчанию — для OLTP средней руки. Провижинеру хватает
 * `maxConnections = 4`: он не обслуживает поток запросов, ему нужна
 * устойчивость к обрывам.
 */
data class PoolConfig(
    /** Жёсткий потолок одновременных соединений. */
    val maxConnections: Int = 8,
    /** Сколько ждать свободное соединение, прежде чем бросить. */
    val acquireTimeout: Duration = 15.seconds,
    /** Простой дольше этого — соединение закрывается при уборке. */
    val idleTimeout: Duration = 5.minutes,
    /** Соединение живёт не дольше этого, даже если активно: смена пароля, DNS. */
    val maxLifetime: Duration = 30.minutes,
    /** Через сколько простаивающее соединение проверяется запросом. */
    val pingInterval: Duration = 1.minutes,
    /**
     * Чем проверять живость.
     *
     * `SELECT 1` работает и в Postgres, и в SQLite. `null` — не проверять
     * вовсе; нужно фейковому драйверу в тестах `korm`.
     */
    val pingQuery: String? = "SELECT 1",
    /**
     * Источник времени.
     *
     * Инжектируется, а не берётся напрямую из `Clock.System`, по двум
     * причинам:
     *
     * * тесты уборки по простою и по времени жизни должны управлять
     *   временем. `runTest` подменяет только задержки, а `Clock.System.now()`
     *   остаётся реальным — проверка таймаутов на нём невозможна;
     * * в продакшене может понадобиться монотонное время вместо системного,
     *   чтобы перевод часов не закрывал соединения пачкой.
     *
     * По умолчанию — системные часы.
     */
    val clock: () -> Instant = { Clock.System.now() },
) {
    init {
        require(maxConnections >= 1) { "maxConnections должен быть >= 1, получено $maxConnections" }
        require(acquireTimeout.isPositive()) { "acquireTimeout должен быть > 0" }
    }
}

/**
 * Пул соединений поверх любого драйвера.
 *
 * ## Как ограничивается число соединений
 *
 * Открыть новое можно, только если `idle` пуст **и**
 * `idle + inUse + creating < maxConnections`. Иначе вызывающий встаёт в
 * очередь. Превысить потолок нельзя даже при ошибке в вызывающем коде.
 *
 * ## Почему состояние под одним `Mutex`
 *
 * `idle`, `inUse` и `creating` меняются согласованно. Атомарные счётчики
 * (которых в `commonMain` и нет) дали бы окно, где `idle` уже пуст, а
 * `creating` ещё не увеличен — и два клиента открыли бы лишние соединения.
 *
 * ## Синхронный `close()` против `suspend`-мьютекса
 *
 * `Connection.close()` синхронный (`AutoCloseable`), а мьютекс требует
 * `suspend`. Разрыв закрыт так:
 *
 * * `close()` кладёт соединение в неограниченный [Channel] через `trySend`
 *   (не блокирует, потокобезопасно, есть в native) и будит ожидающего;
 * * фактический возврат в `idle` делает [drainLocked] — он вызывается из
 *   `suspend`-путей ([acquire], [cleanUp], [withConnection]) и **дополнительно
 *   из счётчиков** через `Mutex.tryLock()`: если мьютекс свободен прямо
 *   сейчас, состояние приводится в порядок немедленно. `tryLock` не
 *   `suspend`, поэтому доступен из геттеров.
 *
 * Почему последнее важно: вызывающий, закрывший соединение вручную и
 * посмотревший `idleCount`, должен увидеть `1`, а не `0`. Иначе утечку не
 * отличить от нормального возврата.
 *
 * ## Об отмене корутин
 *
 * Отмена посреди запроса оставляет протокол в неизвестном состоянии:
 * недочитанный ответ будет прочитан следующим клиентом как его собственный.
 * Поэтому `CancellationException` помечает соединение битым — оно
 * уничтожается, а не возвращается в набор.
 *
 * ## Чем пул отличается от драйверного
 *
 * Здесь нет ни одного знания о конкретной СУБД: всё, что у неё специфично,
 * приезжает через [ConnectionFactory] — открытие, дополнительная проверка
 * живости, очистка при уничтожении. Поэтому `PgConnectionPool` и `SQLitePool`
 * тонкие, а эта механика пишется один раз.
 */
class ConnectionPoolImpl(
    private val config: PoolConfig,
    private val factory: ConnectionFactory,
) : ConnectionPool {

    /**
     * Пул поверх голой лямбды — для тех, кому не нужны хуки [ConnectionFactory]
     * (тесты на фейковом драйвере, скрипты).
     *
     * Внутри это всё равно [ConnectionFactory]: отдельной ветки логики нет,
     * чтобы «простой» конструктор не разъезжался с основным.
     */
    constructor(
        config: PoolConfig,
        factory: suspend () -> Connection,
    ) : this(
        config,
        object : ConnectionFactory {
            override suspend fun open(): Connection = factory()
        },
    )

    private val mutex = Mutex()

    internal class Entry(
        val connection: Connection,
        val createdAt: Instant,
        var lastUsedAt: Instant,
        var lastPingAt: Instant,
    )

    /**
     * Результат ожидания слота.
     *
     * `completed` нужен вместо экспериментального `CompletableDeferred.getCompleted`:
     * при гонке таймаута и выдачи надо понять, успели ли выдать соединение
     * ровно в этот момент. Без этого соединение потерялось бы навсегда.
     */
    private class Waiter {
        val deferred = CompletableDeferred<Handoff>()
        var result: Handoff? = null
        var timedOut = false
    }

    private sealed interface Handoff {
        class Take(val connection: PooledConnection) : Handoff
        /** Слот свободен — открывай сам. */
        data object Create : Handoff
    }

    private class Returned(val pooled: PooledConnection)

    private val idle = ArrayDeque<Entry>()
    private val inUse = mutableSetOf<PooledConnection>()
    private val waiters = ArrayDeque<Waiter>()

    /**
     * Уничтоженные соединения, ждущие [ConnectionFactory.onDiscard].
     *
     * Очередь, а не немедленный вызов, потому что `onDiscard` — `suspend`, а
     * уничтожить соединение приходится и из синхронных путей, и из-под
     * мьютекса. Разбирается на следующем [drainSuspend].
     */
    private val discards = ArrayDeque<Connection>()

    private var creating = 0
    private var closed = false
    private var _totalCreated = 0L
    private var _timeouts = 0L

    private val returns = Channel<Returned>(Channel.UNLIMITED)

    override val maxConnections: Int get() = config.maxConnections

    override val connectionCount: Int
        get() {
            drainNow()
            return idle.size + inUse.size + creating
        }

    override val idleCount: Int
        get() {
            drainNow()
            return idle.size
        }

    override val waitingCount: Int get() = waiters.size
    override val totalCreated: Long get() = _totalCreated
    override val timeouts: Long get() = _timeouts

    /** Текущий момент по инжектированным часам. */
    private fun now(): Instant = config.clock()

    // ---------------------------------------------------------------- возврат

    /**
     * Разбор возвратов без `suspend`.
     *
     * `Mutex.tryLock()` доступен из обычных функций. Если мьютекс занят —
     * уборку сделает тот, кто его держит, либо следующий `suspend`-вход.
     * Для наблюдения состояния этого достаточно: конкуренция здесь короткая
     * и наблюдение всегда может повториться.
     */
    private fun drainNow() {
        // `Channel.isEmpty` экспериментален; `tryReceive` в цикле решает ту же
        // задачу и не требует opt-in.
        if (!mutex.tryLock()) return
        try {
            drainLocked()
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun drainSuspend() {
        val doomed = mutex.withLock {
            drainLocked()
            // Забираем список под мьютексом, а зовём onDiscard вне его: это
            // код драйвера, он может ждать сеть, а держать под замком всю
            // раздачу соединений из-за уборки нельзя.
            if (discards.isEmpty()) {
                emptyList()
            } else {
                val batch = discards.toList()
                discards.clear()
                batch
            }
        }
        for (c in doomed) {
            runCatching { factory.onDiscard(c) }
        }
    }

    /**
     * Закрыть соединение и поставить его на очистку.
     *
     * Только под мьютексом — [discards] разделяется с синхронным [drainNow].
     */
    private fun discardLocked(connection: Connection) {
        runCatching { connection.close() }
        discards.addLast(connection)
    }

    private fun drainLocked() {
        while (true) {
            val r = returns.tryReceive().getOrNull() ?: break
            processReturnLocked(r.pooled)
        }
    }

    private fun onPooledClosed(pooled: PooledConnection) {
        // Ставим возврат в очередь. Разберёт его ближайший `drainSuspend`
        // под мьютексом.
        returns.trySend(Returned(pooled))

        // 🔴 `waiters` — обычный ArrayList, который меняется в `acquire` ПОД
        // мьютексом. Итерировать его здесь без блокировки нельзя: `acquire`
        // в это время может добавлять ожидающего, и `forEach` падает с
        // `ConcurrentModificationException`.
        //
        // Дефект наблюдался на стенде zanoza как «сервис умирает навсегда»:
        // 20 параллельных запросов → одно соединение захвачено, остальные
        // ждут; исключение из `forEach` вылетает внутри `finally` в
        // `withConnection`, и соединение не возвращается в набор. Пул с
        // maxConnections=1 после этого мёртв: `idle=0, inUse=1, waiters=N`
        // навсегда, каждый следующий запрос падает через 10 секунд.
        //
        // Пробуждать надо КОПИЮ списка, снятую под мьютексом. Мьютекс здесь
        // синхронный (`tryLock`), потому что `onPooledClosed` вызывается из
        // не-suspend `close()`.
        val snapshot = if (mutex.tryLock()) {
            try {
                val copy = waiters.toList()
                waiters.clear()
                copy
            } finally {
                mutex.unlock()
            }
        } else {
            // Мьютекс занят: значит прямо сейчас идёт `acquire`/`drain`, и он
            // сам разберёт возврат. Будить некого — очередь пуста или будет
            // обработана. Ничего не делаем: это не потеря, а передача
            // ответственности тому, кто держит замок.
            emptyList()
        }

        for (w in snapshot) {
            w.result = Handoff.Create
            w.deferred.complete(Handoff.Create)
        }
    }

    // ---------------------------------------------------------------- acquire

    override suspend fun acquire(): PooledConnection {
        drainSuspend()
        val deadline = now() + config.acquireTimeout

        while (true) {
            var create = false
            val waiter = Waiter()

            mutex.withLock {
                check(!closed) { "пул закрыт" }
                takeIdleLocked()?.let { return it }

                if (connectionCount < config.maxConnections) {
                    creating++
                    create = true
                } else {
                    waiters.addLast(waiter)
                }
            }

            if (create) {
                try {
                    return createAndWrap()
                } catch (e: Throwable) {
                    // ⚠ NonCancellable ОБЯЗАТЕЛЕН.
                    //
                    // `mutex.withLock` — suspend. В уже отменённой корутине он
                    // бросает CancellationException, не дойдя до тела, поэтому
                    // `creating--` не выполнится. Счётчик `creating` остаётся
                    // завышенным НАВСЕГДА, а `connectionCount = idle + inUse +
                    // creating` — навсегда упёртым в `maxConnections`.
                    //
                    // Наблюдено на стенде: «открыто 8, занято 3, ждут 0» при
                    // том, что Postgres видел 4 соединения и ни одной
                    // `idle in transaction`. Пул считал живыми сокеты, которых
                    // не было, и отказывал в выдаче навсегда.
                    //
                    // Отмена здесь — штатное событие: Ktor отменяет корутину
                    // запроса, когда клиент рвёт соединение по таймауту.
                    withContext(NonCancellable) {
                        mutex.withLock {
                            creating--
                            handoffLocked()
                        }
                    }
                    throw e
                }
            }

            val remaining = deadline - now()
            if (remaining <= Duration.ZERO) {
                mutex.withLock {
                    if (waiters.remove(waiter)) _timeouts++
                }
                throw timeoutError()
            }

            val handoff = withTimeoutOrNull(remaining) {
                waiter.deferred.await().also { waiter.result = it }
            }

            if (handoff == null) {
                // Гонка: соединение могли выдать ровно в момент таймаута.
                // Если оно в очереди — снимаем и считаем таймаут; если уже
                // выдано — забираем, иначе потерялось бы навсегда.
                val raced = mutex.withLock {
                    if (waiters.remove(waiter)) {
                        _timeouts++
                        null
                    } else {
                        waiter.result
                    }
                }
                if (raced is Handoff.Take) return raced.connection
                throw timeoutError()
            }

            when (handoff) {
                is Handoff.Take -> return handoff.connection
                Handoff.Create -> {
                    drainSuspend()
                    continue
                }
            }
        }
    }

    /** Забирает соединение из `idle`, попутно закрывая просроченные. */
    private fun takeIdleLocked(): PooledConnection? {
        while (idle.isNotEmpty()) {
            val e = idle.removeLast()
            if ((now() - e.createdAt) > config.maxLifetime || (now() - e.lastUsedAt) > config.idleTimeout) {
                discardLocked(e.connection)
                continue
            }
            return wrapLocked(e)
        }
        return null
    }

    private fun wrapLocked(e: Entry): PooledConnection {
        val pooled = PooledConnection(e.connection, e, ::onPooledClosed)
        inUse.add(pooled)
        return pooled
    }

    /**
     * Открыть соединение и зарегистрировать его в пуле.
     *
     * ## Почему `creating--` и закрытие в `NonCancellable`
     *
     * `factory.open()` — `suspend`-вызов, уходящий в сеть. Отмена приходит
     * именно сюда. Дальше идёт `mutex.withLock` — тоже `suspend`: в
     * отменённой корутине он бросит, не дойдя до тела, поэтому
     *
     * - `creating--` не выполнится → счётчик навсегда завышен;
     * - уже ОТКРЫТОЕ соединение не попадёт ни в `idle`, ни в `inUse` →
     *   оно потеряно навсегда, а Postgres продолжает его держать.
     *
     * Наблюдено на стенде: «открыто 8, занято 4» при трёх соединениях в
     * `pg_stat_activity`. Четыре слота — фантомы от отменённых `exec`-запросов
     * (клиент рвёт соединение по таймауту, Ktor отменяет корутину).
     *
     * Закрывать надо именно здесь: вызывающий `acquire` про это соединение
     * ещё не знает.
     */
    /**
     * Открыть соединение, но не дольше [timeout].
     *
     * ## Зачем таймаут на открытие, если есть `acquireTimeout`
     *
     * `acquireTimeout` проверяется ДО вызова фабрики — он ограничивает
     * ожидание слота, а не время установки соединения. `factory.open()` —
     * сетевой `suspend` без собственного ограничения: если сервер принял
     * TCP, но молчит на рукопожатии (или Ktor-селектор не доставляет
     * событие), открытие висит **вечно**.
     *
     * Пока оно висит, слот `creating` занят. Восемь таких — и пул мёртв,
     * причём `inUse = 0`: никто ничего не делает, все ждут. Наблюдено на
     * стенде: «открыто 8, занято 2, ждут 0» при пяти сессиях в Postgres,
     * где одна висела в `idle in transaction`, а новые получали от сервера
     * `FATAL: canceling authentication due to timeout`.
     *
     * ## Почему `withTimeout` безопасен здесь
     *
     * Он бросает `TimeoutCancellationException` внутрь `factory.open()`.
     * Драйвер обязан на отмене закрыть свой сокет — это его работа (в
     * `kpostgres` пока НЕ сделано, зафиксировано отдельно). Даже если не
     * закроет, пул перестаёт считать слот занятым и восстанавливается:
     * деградация вместо смерти.
     */
    private suspend fun createAndWrap(timeout: Duration = config.acquireTimeout): PooledConnection {
        // ⚠ Таймаут обязателен, NonCancellable — НЕТ.
        //
        // Проверено на стенде: обёртка открытия в `NonCancellable` делает
        // ХУЖЕ. Зависшее рукопожатие (`kpostgres` создаёт свой
        // `SelectorManager` и не умеет отменяться) перестаёт прерываться
        // вообще: слот `creating` занимается навсегда, восемь таких — и пул
        // мёртв («открыто 8, занято 3, ждут 2», при том что никто ничего не
        // делает).
        //
        // Поэтому наоборот: пусть отмена рвёт открытие, а слот возвращается.
        // Полуоткрытый сокет в Postgres — беда драйвера (`kpostgres` не
        // закрывает сокет при отмене; `FATAL: canceling authentication due to
        // timeout` — его след), но пул при этом остаётся работоспособным.
        // Деградация отдельных сессий лучше смерти всего пула.
        val conn = withTimeoutOrNull(timeout) { factory.open() }
            ?: throw SqlException(
            "не удалось открыть соединение за ${timeout.inWholeMilliseconds} ms: " +
                "фабрика не ответила, слот освобождён",
        )
        try {
            return mutex.withLock {
                creating--
                _totalCreated++
                val now = now()
                wrapLocked(Entry(conn, now, now, now)).also { handoffLocked() }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    creating--
                    handoffLocked()
                }
                // Соединение открыто, но пулу неизвестно — закрываем, иначе
                // оно утечёт вместе с сессией в Postgres.
                runCatching { conn.close() }
            }
            throw e
        }
    }

    /** Обрабатывает возврат. Вызывается только под мьютексом. */
    private fun processReturnLocked(pooled: PooledConnection) {
        if (!inUse.remove(pooled)) return // уже разобран
        val e = pooled.entryForPool

        val reusable = !pooled.isBrokenForPool &&
            !pooled.isClosed &&
            runCatching { e.connection.isReadyForQuery }.getOrDefault(false)

        if (!reusable) {
            discardLocked(e.connection)
            handoffLocked()
            return
        }

        e.lastUsedAt = now()
        idle.addLast(e)
        handoffLocked()
    }

    /**
     * Раздаёт освободившиеся слоты ожидающим.
     *
     * Сначала отдать готовое из `idle`, потом разрешить открыть новое:
     * ожидающий, получивший [Handoff.Create], на следующем витке сам
     * увеличит `creating` под мьютексом.
     */
    private fun handoffLocked() {
        while (waiters.isNotEmpty()) {
            val w = waiters.removeFirst()
            val fromIdle = takeIdleLocked()
            if (fromIdle != null) {
                val h = Handoff.Take(fromIdle)
                w.result = h
                w.deferred.complete(h)
                continue
            }
            if (connectionCount < config.maxConnections) {
                w.result = Handoff.Create
                w.deferred.complete(Handoff.Create)
                continue
            }
            waiters.addFirst(w)
            return
        }
    }

    // ------------------------------------------------------------ withConnection

    override suspend fun <T> withConnection(block: suspend (PooledConnection) -> T): T {
        drainSuspend()
        val c = acquire()
        try {
            return block(c)
        } catch (e: Throwable) {
            if (e is ConnectionLostException || e is CancellationException) {
                c.markBroken()
            }
            throw e
        } finally {
            // ⚠ NonCancellable: `drainSuspend` — suspend, и в отменённой
            // корутине он бросит, не вернув соединение в idle. `c.close()` не
            // suspend и слот освободит, но вернуть его в очередь будет некому.
            //
            // Это тот же класс дефекта, что в `Connection.transaction`:
            // очистка ресурсов обязана переживать отмену, иначе пул тихо
            // теряет слоты, а Postgres о них ничего не знает.
            withContext(NonCancellable) {
                c.close()
                drainSuspend()
            }
        }
    }

    // ---------------------------------------------------------------- cleanUp

    override suspend fun cleanUp(): Int {
        drainSuspend()
        return mutex.withLock {
            var closedCount = 0
            val keep = ArrayDeque<Entry>()
            val ping = config.pingQuery

            for (e in idle) {
                if ((now() - e.createdAt) > config.maxLifetime || (now() - e.lastUsedAt) > config.idleTimeout) {
                    discardLocked(e.connection)
                    closedCount++
                    continue
                }

                // Проверка живости: сначала запрос из конфигурации, затем слово
                // драйвера. Основание то же, что у пинга — простой дольше
                // `pingInterval`: иначе [ConnectionFactory.validate] превращался
                // в лишний запрос на каждом вызове.
                if ((now() - e.lastPingAt) > config.pingInterval) {
                    val alive =
                        (ping == null || runCatching { e.connection.executeUpdate(ping) }.isSuccess) &&
                            runCatching { factory.validate(e.connection) }.getOrDefault(false)
                    if (!alive) {
                        discardLocked(e.connection)
                        closedCount++
                        continue
                    }
                    e.lastPingAt = now()
                }

                keep.addLast(e)
            }

            idle.clear()
            idle.addAll(keep)
            handoffLocked()
            closedCount
        }
    }

    // ------------------------------------------------------------------ close

    /**
     * Закрывает простаивающие соединения и запрещает брать новые.
     *
     * [ConnectionFactory.onDiscard] здесь не вызывается: close синхронный, а
     * очистка — `suspend`, и заводить её в обход очереди означало бы гонку с
     * тем, кто уже стоит на мьютексе. Драйверу, которому нужно что-то мыть на
     * завершении, хватает собственного `close()` на соединении — он здесь
     * вызывается.
     */
    override fun close() {
        closed = true
        returns.close()
        while (idle.isNotEmpty()) {
            runCatching { idle.removeFirst().connection.close() }
        }
    }

    private fun timeoutError() = SqlException(
        "не дождались свободного соединения за ${config.acquireTimeout}: " +
            "открыто ${connectionCount}, занято ${inUse.size}, ждут ${waiters.size}",
    )
}
