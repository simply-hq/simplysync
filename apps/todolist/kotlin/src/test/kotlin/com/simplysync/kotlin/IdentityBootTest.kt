package com.simplysync.kotlin

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdentityBootTest {
    private val schema = Schema(mapOf("note" to mapOf("id" to Column.id("note"), "body" to Column.nonEmptyString)))
    private val name = "boot"
    private val mnemonicKey = "$name:mnemonic"

    @Test
    fun anInvalidExternalAppOwnerNeverOverwritesTheStoredCredential() = runBlocking {
        val phrase = Bip39.generate()
        val storage = InMemorySecureStorage(mapOf(mnemonicKey to phrase))
        val dbPath = Files.createTempFile("boot", ".db").toFile().also { it.deleteOnExit() }.path
        val engine = createSync(SyncEngineDeps(makeDriver = { JdbcSqliteDriver(dbPath) }, secureStorage = storage))(
            schema,
            SyncEngineConfig(name = name, externalAppOwner = AppOwner("", "not a phrase", "", null)),
        )
        try {
            engine.ready()
            assertNull(engine.appOwner())
            assertEquals(phrase, storage.getItem(mnemonicKey))
        } finally {
            engine.close()
        }
    }
}
