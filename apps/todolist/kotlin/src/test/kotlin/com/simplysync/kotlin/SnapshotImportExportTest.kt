package com.simplysync.kotlin

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Parity with the TypeScript engine's db-export-import.test.ts, plus the
 * cross-engine vectors: typescript-snapshot.json (written by the TypeScript
 * engine, see generate-typescript-snapshot.ts beside it) must import here, and
 * [writesTheKotlinVectorForTheTypeScriptTest] writes the file the TypeScript
 * engine's kotlin-snapshot.test.ts imports.
 */
class SnapshotImportExportTest {
    // Same tables and columns as generate-typescript-snapshot.ts.
    private val schema = Schema(
        mapOf(
            "account" to mapOf("id" to Column.id("Account"), "name" to Column.nonEmptyString),
            "ledger" to mapOf(
                "id" to Column.id("Ledger"),
                "accountId" to Column.id("Account"),
                "amount" to Column.finiteNumber,
                "note" to Column.nullable(Column.nonEmptyString),
            ),
        ),
    )
    private val name = "snapshot"
    private val mnemonicKey = "$name:mnemonic"
    private val profileKey = "$name:mnemonicIdentityProfile"
    private val retiringKey = "$name:retiringOwner"
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val pretty = Json { prettyPrint = true }
    private val devices = mutableListOf<Device>()

    private inner class Device(
        val storage: SecureStorage = InMemorySecureStorage(),
        val dbPath: String = Files.createTempFile("snapshot", ".db").toFile().also { it.deleteOnExit() }.path,
        relays: List<OwnerRelay> = emptyList(),
        profile: MnemonicIdentityProfile? = null,
        external: AppOwner? = null,
    ) {
        @Volatile lateinit var driver: JdbcSqliteDriver
        val engine = createSync(
            SyncEngineDeps(makeDriver = { JdbcSqliteDriver(dbPath).also { driver = it } }, secureStorage = storage),
        )(
            schema,
            SyncEngineConfig(
                name = name,
                transports = relays.map { Transport(it.url) },
                externalAppOwner = external,
                syncIntervalMs = 3_600_000,
                mnemonicIdentityProfile = profile,
            ),
        ).also { devices += this }

        suspend fun ready(): Device = apply { engine.ready() }
        suspend fun owner(): AppOwner = engine.appOwner()!!
        fun select(sql: String) = driver.select(sql)
        fun rows(table: String): List<String> =
            select("select * from \"$table\" order by id").map { row -> JsonValue.Obj(row.mapValues { it.value.toJson() }).canonical() }
        fun meta(): Map<String, String> = select("select key, value from _sync_meta").associate {
            (it["key"] as SqliteValue.Text).value to (it["value"] as SqliteValue.Text).value
        }
        fun count(table: String): Long = (select("select count(*) as c from \"$table\"").single()["c"] as SqliteValue.Integer).value
        fun setMeta(key: String, value: String) = driver.exec(
            "insert into _sync_meta (key, value) values (?, ?) on conflict(key) do update set value = excluded.value",
            listOf(SqliteValue.Text(key), SqliteValue.Text(value)),
        )

        /** Everything an import may change: owner, secure storage, every table. */
        fun fingerprint(): List<Any?> = listOf(
            engine.currentOwner,
            storage.getItem(mnemonicKey),
            storage.getItem(profileKey),
            storage.getItem(retiringKey),
        ) + listOf("account", "ledger", "_sync_outbox", "_sync_seen", "_sync_deferred", "_sync_meta").map { table ->
            select("select * from \"$table\" order by 1")
        }
    }

    @After
    fun tearDown() {
        devices.forEach { runCatching { it.engine.close() } }
        RelayTransportFactory.reset()
    }

    private suspend inline fun <reified T : Throwable> refuses(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError("expected ${T::class.simpleName}, got $e", e)
        }
        fail("expected ${T::class.simpleName}")
        throw IllegalStateException()
    }

    /** Two accounts (one a tombstone), two ledger rows, and relay metadata. */
    private suspend fun seeded(device: Device = Device()): Device {
        device.ready()
        val checking = device.engine.insert("account", "name" to "Checking").id!!
        device.engine.insert("ledger", "accountId" to checking, "amount" to -450, "note" to null)
        device.engine.insert("ledger", "accountId" to checking, "amount" to 12.5, "note" to "café ☕")
        val old = device.engine.insert("account", "name" to "Old").id!!
        device.engine.delete("account", old)
        device.setMeta("cursor:http://relay.test", "99")
        device.setMeta("epoch:http://relay.test", "epoch-1")
        device.setMeta("relay:history", "1")
        device.setMeta("push:http://relay.test", "zzzz")
        device.setMeta("backfill:http://relay.test", "1")
        return device
    }

    /** A target that already holds different data and a different owner. */
    private suspend fun occupied(device: Device = Device()): Device {
        device.ready()
        device.engine.insert("account", "name" to "Keep me")
        return device
    }

    private fun expectRestored(target: Device, source: Device, sourceOwner: AppOwner) {
        assertEquals(sourceOwner, target.engine.currentOwner)
        assertEquals(sourceOwner.recoveryKey, target.storage.getItem(mnemonicKey))
        assertEquals(source.rows("account"), target.rows("account"))
        assertEquals(source.rows("ledger"), target.rows("ledger"))
        assertEquals(1, target.select("select id from account where isDeleted = 1").size)
        val meta = target.meta()
        for (key in listOf("hlc:time", "hlc:counter", "cursor:http://relay.test", "epoch:http://relay.test", "relay:history")) {
            assertEquals(key, source.meta()[key], meta[key])
        }
        // Delivery state starts clean so every relay is re-seeded.
        assertNull(meta["push:http://relay.test"])
        assertNull(meta["backfill:http://relay.test"])
        assertEquals(0, target.count("_sync_outbox"))
        assertEquals(0, target.count("_sync_seen"))
        assertEquals(0, target.count("_sync_deferred"))
    }

    // ----- Round trips --------------------------------------------------------

    @Test
    fun recoveryKeyedRoundTripReplacesADeviceThatHadOtherData() = runBlocking<Unit> {
        val a = seeded()
        val owner = a.owner()
        val file = a.engine.exportDatabase()
        assertEquals("recovery-phrase", json.decodeFromString(EncryptedEnvelopeV1.serializer(), file).keying)

        val b = occupied()
        b.storage.setItem(retiringKey, IdentityDeriver.createRecoveryKey())
        val retiring = b.storage.getItem(retiringKey)
        val keepQuery = b.engine.createQuery("select name from \"account\" where \"isDeleted\" = 0 order by name") { it.string("name") }
        val live = b.engine.liveQuery(keepQuery)
        assertEquals(listOf("Keep me"), live.value)
        assertNotEquals(owner.id, b.owner().id)

        b.engine.importDatabase(file, recoveryKey = owner.recoveryKey)

        expectRestored(b, a, owner)
        assertEquals("simplysync-v1", b.storage.getItem(profileKey))
        assertEquals("simplysync-v1", b.meta()[MNEMONIC_PROFILE_META])
        assertEquals(retiring, b.storage.getItem(retiringKey)) // left alone, as in TypeScript
        assertEquals(listOf("Checking"), live.value) // queries refreshed

        // The clock was reseeded: the next write sorts above everything imported.
        val maxImported = b.select("select max(updatedAt) as m from ledger").single()["m"] as SqliteValue.Text
        b.engine.insert("account", "name" to "After")
        val after = b.select("select updatedAt from account where name = 'After'").single()["updatedAt"] as SqliteValue.Text
        assertTrue(Hlc.compare(after.value, maxImported.value) > 0)

        // A reboot on the same storage and database stays on the imported owner.
        b.engine.close()
        val reopened = Device(b.storage, b.dbPath).ready()
        assertEquals(owner.id, reopened.owner().id)
    }

    @Test
    fun passphraseRoundTripNeedsOnlyThePassphrase() = runBlocking<Unit> {
        val a = seeded()
        val owner = a.owner()
        val file = a.engine.exportDatabase(passphrase = "hunter2")
        val envelope = json.decodeFromString(EncryptedEnvelopeV1.serializer(), file)
        assertEquals("passphrase", envelope.keying)
        assertEquals(SnapshotCrypto.DEFAULT_ITERATIONS, envelope.kdf!!.iterations)

        val b = occupied()
        b.engine.importDatabase(file, passphrase = "hunter2")
        expectRestored(b, a, owner)
    }

    @Test
    fun anEmptyPassphraseSelectsRecoveryKeying() = runBlocking<Unit> {
        val a = seeded()
        val file = a.engine.exportDatabase(passphrase = "")
        assertEquals("recovery-phrase", json.decodeFromString(EncryptedEnvelopeV1.serializer(), file).keying)
        // The default credential is this device's own.
        a.engine.importDatabase(file)
        assertEquals(2, a.count("account"))
    }

    @Test
    fun nativeSf1KeyRoundTrips() = runBlocking<Unit> {
        val key = IdentityDeriver.createRecoveryKey()
        val a = Device(InMemorySecureStorage(mapOf(mnemonicKey to key))).ready()
        a.engine.insert("account", "name" to "Native key account")
        val file = a.engine.exportDatabase()

        val b = occupied()
        b.engine.importDatabase(file, recoveryKey = key)
        assertEquals(key, b.owner().recoveryKey)
        assertNull(b.owner().mnemonic)
        assertEquals(1, b.count("account"))
        val plaintext = SnapshotCrypto.decryptStringWithKey(
            SnapshotCrypto.deriveBackupKeyBytes(key), json.decodeFromString(EncryptedEnvelopeV1.serializer(), file),
        )
        val fields = Json.parseToJsonElement(plaintext).jsonObject
        assertEquals(key, fields["recoveryKey"]!!.jsonPrimitive.content)
        assertNull(fields["mnemonic"])
    }

    @Test
    fun exportIsCanonicalJsonWithTheTypeScriptFieldNames() = runBlocking<Unit> {
        val a = seeded()
        val owner = a.owner()
        val file = a.engine.exportDatabase()
        val plaintext = SnapshotCrypto.decryptStringWithKey(
            SnapshotCrypto.deriveBackupKeyBytes(owner.recoveryKey), json.decodeFromString(EncryptedEnvelopeV1.serializer(), file),
        )
        val parsed = JsonValue.from(Json.parseToJsonElement(plaintext)) as JsonValue.Obj
        assertEquals(parsed.canonical(), plaintext)
        assertEquals(
            setOf("format", "version", "exportedAt", "recoveryKey", "mnemonic", "tables", "meta"),
            parsed.fields.keys,
        )
        assertEquals(owner.recoveryKey, (parsed.fields["recoveryKey"] as JsonValue.Str).value)
        assertEquals(owner.mnemonic, (parsed.fields["mnemonic"] as JsonValue.Str).value)
        assertTrue(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z""").matches((parsed.fields["exportedAt"] as JsonValue.Str).value))
        val meta = (parsed.fields["meta"] as JsonValue.Obj).fields.keys
        assertTrue(meta.containsAll(listOf("hlc:time", "hlc:counter", "cursor:http://relay.test", "epoch:http://relay.test", "relay:history")))
        assertTrue(meta.none { it.startsWith("push:") || it.startsWith("backfill:") || it == MNEMONIC_PROFILE_META })
    }

    // ----- TypeScript vector --------------------------------------------------

    private val typescript: JsonObject by lazy {
        Json.parseToJsonElement(javaClass.getResource("/typescript-snapshot.json")!!.readText()).jsonObject
    }

    private fun expectTypeScriptVector(target: Device) {
        val expected = typescript["expected"]!!.jsonObject
        val tables = expected["tables"]!!.jsonObject
        for (table in listOf("account", "ledger")) {
            val want = (JsonValue.from(tables[table]!!) as JsonValue.Arr).items.map { it.canonical() }.sorted()
            assertEquals(table, want, target.rows(table).sorted())
        }
        val meta = expected["meta"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
        for ((key, value) in meta) assertEquals(key, value, target.meta()[key])
        assertNull(target.meta()["push:http://relay.test"])
        val owner = target.engine.currentOwner!!
        assertEquals(typescript["ownerId"]!!.jsonPrimitive.content, owner.id)
        assertEquals(typescript["recoveryKey"]!!.jsonPrimitive.content, owner.mnemonic)
    }

    @Test
    fun importsARecoveryKeyedSnapshotWrittenByTypeScript() = runBlocking<Unit> {
        val b = occupied()
        b.engine.importDatabase(
            typescript["recoveryKeyed"].toString(),
            recoveryKey = typescript["recoveryKey"]!!.jsonPrimitive.content,
        )
        expectTypeScriptVector(b)
    }

    @Test
    fun importsAPassphraseSnapshotWrittenByTypeScriptWithAnNfkcEquivalentPassphrase() = runBlocking<Unit> {
        val passphrase = typescript["passphrase"]!!.jsonPrimitive.content
        val b = occupied()
        b.engine.importDatabase(typescript["passphraseKeyed"].toString(), passphrase = passphrase)
        expectTypeScriptVector(b)

        // TypeScript NFKC-normalizes before PBKDF2; the ligature and the
        // combining ring must reach the same key in their composed spellings.
        val composed = "fix-the-\u00C5le"
        assertNotEquals(composed, passphrase)
        val c = occupied()
        c.engine.importDatabase(typescript["passphraseKeyed"].toString(), passphrase = composed)
        expectTypeScriptVector(c)
    }

    // ----- Rejections leave everything untouched ------------------------------

    private fun sealed(body: String, passphrase: String = "pw"): String =
        json.encodeToString(
            EncryptedEnvelopeV1.serializer(),
            SnapshotCrypto.encryptStringWithPassphrase(passphrase, body, iterations = 1000),
        )

    private fun accountRow(
        id: String,
        name: String = "Row",
        updatedAt: String = "0000000001-0000-devA",
        isDeleted: String = "0",
        extra: String = "",
    ) = """{"id":"$id","name":"$name","createdAt":"2026-01-01T00:00:00.000Z","updatedAt":"$updatedAt","isDeleted":$isDeleted$extra}"""

    private fun body(credentials: String, tables: String = """{"account":[]}""", meta: String = "{}") =
        """{"format":"simplysync-db-snapshot","version":1,"exportedAt":"2026-01-01T00:00:00.000Z",$credentials"tables":$tables,"meta":$meta}"""

    private suspend fun assertRefusedUntouched(
        file: String,
        recoveryKey: String? = null,
        passphrase: String? = null,
        message: Regex? = null,
    ): Throwable {
        val target = occupied()
        target.storage.setItem(retiringKey, IdentityDeriver.createRecoveryKey())
        val before = target.fingerprint()
        val error = refuses<Exception> { target.engine.importDatabase(file, recoveryKey, passphrase) }
        if (message != null) assertTrue("${error.message}", message.containsMatchIn(error.message ?: ""))
        assertEquals(before, target.fingerprint())
        return error
    }

    @Test
    fun rejectsEveryBadFileOrSecretWithNothingChanged() = runBlocking<Unit> {
        val a = seeded()
        val owner = a.owner()
        val other = Device().ready().owner()
        val recoveryFile = a.engine.exportDatabase()
        val key = owner.recoveryKey

        // Wrong owner, invalid credential, missing passphrase, garbage.
        assertRefusedUntouched(recoveryFile, recoveryKey = other.recoveryKey, message = Regex("different recovery key"))
        assertRefusedUntouched(recoveryFile, recoveryKey = "not a credential", message = Regex("Invalid recovery key"))
        assertRefusedUntouched(sealed(body(""""recoveryKey":"$key",""")), message = Regex("passphrase-protected"))
        assertEquals("invalidEnvelope", assertRefusedUntouched("not json at all", passphrase = "pw").message)
        assertEquals(
            "invalidEnvelope",
            assertRefusedUntouched("""{"format":"simplysync-db-snapshot","version":2}""", passphrase = "pw").message,
        )
        // Wrong passphrase, and a tampered tag.
        assertEquals("decryptFailed", assertRefusedUntouched(sealed(body(""""recoveryKey":"$key","""), "right"), passphrase = "wrong").message)
        val envelope = json.decodeFromString(EncryptedEnvelopeV1.serializer(), recoveryFile)
        val tag = Base64Url.decode(envelope.cipher.tag)!!.also { it[0] = (it[0].toInt() xor 1).toByte() }
        val tampered = json.encodeToString(EncryptedEnvelopeV1.serializer(), envelope.copy(cipher = envelope.cipher.copy(tag = Base64Url.encode(tag))))
        assertEquals("decryptFailed", assertRefusedUntouched(tampered, recoveryKey = key).message)

        // Malformed contents.
        assertRefusedUntouched(sealed("not json"), passphrase = "pw", message = Regex("corrupted"))
        assertRefusedUntouched(sealed(body("")), passphrase = "pw", message = Regex("not recognized"))
        assertRefusedUntouched(sealed(body(""""recoveryKey":7,""")), passphrase = "pw", message = Regex("not recognized"))
        assertRefusedUntouched(sealed(body(""""recoveryKey":"$key",""", tables = "[]")), passphrase = "pw", message = Regex("not recognized"))
        assertRefusedUntouched(sealed(body(""""recoveryKey":"$key",""", meta = """{"cursor:x":1}""")), passphrase = "pw", message = Regex("must be a string"))
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key",""", tables = """{"account":[${accountRow("x", updatedAt = "not-an-hlc")}]}""")),
            passphrase = "pw", message = Regex("updatedAt"),
        )
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key",""", tables = """{"account":[${accountRow("x", isDeleted = "2")}]}""")),
            passphrase = "pw", message = Regex("isDeleted"),
        )
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key",""", tables = """{"account":[{"id":"x","name":"No system columns"}]}""")),
            passphrase = "pw", message = Regex("missing createdAt"),
        )
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key",""", tables = """{"account":[${accountRow("dup", "first")},${accountRow("dup", "second")}]}""")),
            passphrase = "pw", message = Regex("duplicate id"),
        )
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key",""", tables = """{"future":[7]}""")),
            passphrase = "pw", message = Regex("malformed row"),
        )
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"no such credential",""")), passphrase = "pw", message = Regex("invalid recovery key"),
        )

        // Conflicting embedded credentials: the two fields disagree, or the
        // inner credential is not the owner the envelope names.
        assertRefusedUntouched(
            sealed(body(""""recoveryKey":"$key","mnemonic":"${other.mnemonic}",""")), passphrase = "pw", message = Regex("conflicting"),
        )
        val mismatched = json.encodeToString(
            EncryptedEnvelopeV1.serializer(),
            SnapshotCrypto.encryptStringWithKey(
                SnapshotCrypto.deriveBackupKeyBytes(key), body(""""recoveryKey":"${other.recoveryKey}","""), owner.id,
            ),
        )
        assertRefusedUntouched(mismatched, recoveryKey = key, message = Regex("conflicting"))
    }

    @Test
    fun aFailedReplacementRollsBackRowsAndRestoresThePreviousCredential() = runBlocking<Unit> {
        val a = seeded()
        val file = a.engine.exportDatabase()
        val key = a.owner().recoveryKey

        val target = occupied()
        val before = target.fingerprint()
        val ownerBefore = target.owner()
        target.driver.exec(
            "create trigger reject_snapshot_row before insert on ledger when new.amount = 12.5 " +
                "begin select raise(abort, 'injected snapshot failure'); end",
        )
        val error = refuses<Exception> { target.engine.importDatabase(file, recoveryKey = key) }
        assertTrue("${error.message}", error.message!!.contains("injected snapshot failure"))
        assertEquals(before, target.fingerprint())

        // The durable credential was written back, not only the in-memory owner.
        target.engine.close()
        val reopened = Device(target.storage, target.dbPath).ready()
        assertEquals(ownerBefore.id, reopened.owner().id)
        assertEquals(listOf("Keep me"), reopened.select("select name from account").map { (it["name"] as SqliteValue.Text).value })
    }

    @Test
    fun aWriteBackFailureSaysSo() = runBlocking<Unit> {
        val a = seeded()
        val file = a.engine.exportDatabase()
        val key = a.owner().recoveryKey
        // Accepts the import's credential write, then refuses the write-back.
        val storage = object : SecureStorage {
            val inner = InMemorySecureStorage()
            var writes = 0
            var armed = false
            override fun getItem(key: String) = inner.getItem(key)
            override fun setItem(key: String, value: String) {
                if (armed && key == mnemonicKey && ++writes == 2) throw IOException("keystore unavailable")
                inner.setItem(key, value)
            }
            override fun removeItem(key: String) = inner.removeItem(key)
        }
        val target = occupied(Device(storage))
        storage.armed = true
        target.driver.exec("create trigger reject before insert on account begin select raise(abort, 'injected'); end")
        val error = refuses<EngineException> { target.engine.importDatabase(file, recoveryKey = key) }
        assertTrue("${error.message}", error.message!!.contains("could not be restored"))
        assertTrue("${error.message}", error.message!!.contains("injected"))
    }

    // ----- Schema tolerance ---------------------------------------------------

    @Test
    fun unknownTablesAndColumnsAreIgnoredAndMissingOnesStayEmpty() = runBlocking<Unit> {
        val key = Device().ready().owner().recoveryKey
        val file = sealed(
            body(
                """"recoveryKey":"$key",""",
                tables = """{"account":[${accountRow("acct-1", "Kept", extra = ""","color":"red"""")}],"budget":[{"id":"b1","anything":"at all"}]}""",
            ),
        )
        val target = occupied()
        target.engine.insert("ledger", "accountId" to "x", "amount" to 1)
        target.engine.importDatabase(file, passphrase = "pw")
        assertEquals(listOf("Kept"), target.select("select name from account").map { (it["name"] as SqliteValue.Text).value })
        // No "ledger" in the file: the table is replaced by nothing.
        assertEquals(0, target.count("ledger"))
        assertEquals(key, target.owner().recoveryKey)

        // A row missing a column this build has reads NULL there.
        val sparse = sealed(
            body(
                """"recoveryKey":"$key",""",
                tables = """{"ledger":[{"id":"l1","accountId":"a","createdAt":"c","updatedAt":"0000000001-0000-devA","isDeleted":0}]}""",
            ),
        )
        target.engine.importDatabase(sparse, passphrase = "pw")
        val row = target.select("select amount, note from ledger").single()
        assertEquals(SqliteValue.Null, row["amount"])
        assertEquals(SqliteValue.Null, row["note"])
    }

    // ----- Relays are re-seeded -----------------------------------------------

    private suspend fun until(check: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < deadline) {
            if (check()) return
            delay(5)
        }
        throw AssertionError("condition never held")
    }

    @Test
    fun anEditStillPendingInTheExportersOutboxReachesTheRelayFromTheImporter() = runBlocking<Unit> {
        val relay = OwnerRelay("http://relay.test")
        RelayTransportFactory.create = { base, ownerId, token ->
            if (base == relay.url) relay.transport(ownerId, token) else throw IOException("no route to $base")
        }
        val a = Device(relays = listOf(relay)).ready()
        a.engine.insert("account", "name" to "Synced")
        a.engine.sync()
        val owner = a.owner()
        assertEquals(1, relay.eventIds(owner.id).size)

        // The exporter goes offline with an edit queued, then exports.
        relay.offline = true
        a.engine.insert("account", "name" to "Pending")
        a.engine.sync()
        assertEquals(1, relay.eventIds(owner.id).size)
        val file = a.engine.exportDatabase()
        a.engine.close()
        relay.offline = false

        val b = Device(relays = listOf(relay)).ready()
        b.engine.importDatabase(file, recoveryKey = owner.recoveryKey)
        b.engine.sync()
        until { relay.eventIds(owner.id).size == 2 }
        val rows = b.select("select updatedAt from account").map { (it["updatedAt"] as SqliteValue.Text).value }.sorted()
        assertEquals(rows, relay.eventIds(owner.id).sorted())
        assertTrue(relay.mismatchedPushes.isEmpty())
        assertEquals("1", b.meta()["backfill:http://relay.test"])
        val fresh = IdentityDeriver.derive(owner.recoveryKey)
        assertTrue(relay.owner(owner.id)!!.events.any { Envelope.decrypt(fresh, it).value["name"] == JsonValue.Str("Pending") })
    }

    // ----- Identity profiles and externalAppOwner ----------------------------

    /** A Kotlin owner on the legacy Evolu profile, recorded the way an upgraded install records it. */
    private suspend fun legacySource(phrase: String = Bip39.generate()): Device {
        val d = Device(InMemorySecureStorage(mapOf(mnemonicKey to phrase, profileKey to "evolu-v1"))).ready()
        assertEquals(IdentityDeriver.derive(phrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1).ownerId, d.owner().id)
        d.engine.insert("account", "name" to "Legacy")
        return d
    }

    @Test
    fun aLegacyProfileOwnerRoundTripsOnKotlinInBothKeyings() = runBlocking<Unit> {
        val a = legacySource()
        val owner = a.owner()
        val recoveryFile = a.engine.exportDatabase()
        val passphraseFile = a.engine.exportDatabase(passphrase = "pw")

        // The phrase is not under the standard fields, so other engines refuse
        // the file instead of deriving the SimplySync-profile owner from it.
        val plaintext = SnapshotCrypto.decryptStringWithKey(
            SnapshotCrypto.deriveBackupKeyBytes(owner.recoveryKey),
            json.decodeFromString(EncryptedEnvelopeV1.serializer(), recoveryFile),
        )
        val fields = Json.parseToJsonElement(plaintext).jsonObject
        assertNull(fields["recoveryKey"])
        assertNull(fields["mnemonic"])
        assertEquals(owner.recoveryKey, fields[LEGACY_EVOLU_MNEMONIC_FIELD]!!.jsonPrimitive.content)
        assertEquals(owner.id, json.decodeFromString(EncryptedEnvelopeV1.serializer(), recoveryFile).ownerId)

        for ((file, args) in listOf(recoveryFile to (owner.recoveryKey to null), passphraseFile to (null to "pw"))) {
            val b = occupied()
            b.engine.importDatabase(file, recoveryKey = args.first, passphrase = args.second)
            assertEquals(owner, b.engine.currentOwner)
            assertEquals("evolu-v1", b.storage.getItem(profileKey))
            assertEquals("evolu-v1", b.meta()[MNEMONIC_PROFILE_META])
            assertEquals(listOf("Legacy"), b.select("select name from account").map { (it["name"] as SqliteValue.Text).value })
            b.engine.close()
            assertEquals(owner.id, Device(b.storage, b.dbPath).ready().owner().id)
        }

        // An app pinned to the SimplySync profile cannot hold that owner.
        val pinned = occupied(Device(profile = MnemonicIdentityProfile.SIMPLYSYNC_V1))
        val before = pinned.fingerprint()
        val error = refuses<EngineException> { pinned.engine.importDatabase(passphraseFile, passphrase = "pw") }
        assertTrue("${error.message}", error.message!!.contains("legacy"))
        assertEquals(before, pinned.fingerprint())
    }

    @Test
    fun aSimplySyncSnapshotMovesALegacyDeviceToTheSimplySyncProfile() = runBlocking<Unit> {
        val a = seeded()
        val file = a.engine.exportDatabase()
        val b = legacySource()
        b.engine.importDatabase(file, recoveryKey = a.owner().recoveryKey)
        assertEquals(a.owner().id, b.owner().id)
        assertEquals("simplysync-v1", b.storage.getItem(profileKey))
        b.engine.close()
        assertEquals(a.owner().id, Device(b.storage, b.dbPath).ready().owner().id)
    }

    @Test
    fun externalAppOwnerImportsOnlyItsOwnBackupAndLeavesSecureStorageAlone() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val identity = IdentityDeriver.derive(phrase)
        val external = AppOwner(identity.ownerId, identity.recoveryKey, identity.relayAuth, identity.mnemonic)
        val a = Device(external = external).ready()
        a.engine.insert("account", "name" to "Mine")
        val own = a.engine.exportDatabase(passphrase = "pw")
        val foreign = seeded().engine.exportDatabase(passphrase = "pw")

        val b = occupied(Device(external = external))
        val before = b.fingerprint()
        val error = refuses<EngineException> { b.engine.importDatabase(foreign, passphrase = "pw") }
        assertTrue("${error.message}", error.message!!.contains("externalAppOwner"))
        assertEquals(before, b.fingerprint())

        val storedBefore = b.storage.getItem(mnemonicKey)
        b.engine.importDatabase(own, passphrase = "pw")
        assertEquals(listOf("Mine"), b.select("select name from account").map { (it["name"] as SqliteValue.Text).value })
        assertEquals(storedBefore, b.storage.getItem(mnemonicKey))
        assertEquals(external.id, b.owner().id)
    }

    // ----- Vector for the TypeScript engine test -------------------------------

    /**
     * Writes packages/simplysync-engine/test/fixtures/kotlin-snapshot.json:
     *   ./gradlew test --tests '*SnapshotImportExportTest*' \
     *     -PsnapshotFixtureOut=$PWD/../../../packages/simplysync-engine/test/fixtures/kotlin-snapshot.json
     */
    @Test
    fun writesTheKotlinVectorForTheTypeScriptTest() = runBlocking<Unit> {
        val out = System.getProperty("snapshotFixtureOut")
        assumeTrue("set -PsnapshotFixtureOut to regenerate", out != null)
        val a = seeded()
        val owner = a.owner()
        val passphrase = "ﬁx-the-A\u030Ale"
        val legacy = legacySource()
        val legacyOwner = legacy.owner()
        fun element(text: String) = Json.parseToJsonElement(text)
        fun str(s: String) = kotlinx.serialization.json.JsonPrimitive(s)
        // The expected contents are the file's own, decrypted.
        val recoveryFile = a.engine.exportDatabase()
        val inner = element(
            SnapshotCrypto.decryptStringWithKey(
                SnapshotCrypto.deriveBackupKeyBytes(owner.recoveryKey),
                json.decodeFromString(EncryptedEnvelopeV1.serializer(), recoveryFile),
            ),
        ).jsonObject
        val fixture = JsonObject(
            linkedMapOf(
                "generatedBy" to str("apps/todolist/kotlin/src/test/kotlin/com/simplysync/kotlin/SnapshotImportExportTest.kt (writesTheKotlinVectorForTheTypeScriptTest)"),
                "recoveryKey" to str(owner.recoveryKey),
                "passphrase" to str(passphrase),
                "ownerId" to str(owner.id),
                "recoveryKeyed" to element(recoveryFile),
                "passphraseKeyed" to element(a.engine.exportDatabase(passphrase = passphrase)),
                "expected" to JsonObject(mapOf("tables" to inner["tables"]!!, "meta" to inner["meta"]!!)),
                "legacy" to JsonObject(
                    linkedMapOf(
                        "recoveryKey" to str(legacyOwner.recoveryKey),
                        "ownerId" to str(legacyOwner.id),
                        "simplySyncOwnerId" to str(IdentityDeriver.derive(legacyOwner.recoveryKey).ownerId),
                        "recoveryKeyed" to element(legacy.engine.exportDatabase()),
                        "passphraseKeyed" to element(legacy.engine.exportDatabase(passphrase = passphrase)),
                    ),
                ),
            ),
        )
        File(out!!).apply { parentFile.mkdirs() }.writeText(pretty.encodeToString(JsonObject.serializer(), fixture) + "\n")
    }
}
