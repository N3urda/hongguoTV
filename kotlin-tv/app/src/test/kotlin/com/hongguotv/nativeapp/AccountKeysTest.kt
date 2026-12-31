// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Test

class AccountKeysTest {
    private val key = KeyGenerator.getInstance("AES").generateKey()

    @Test fun existingKeyIsNeverReplaced() {
        val keys = AccountKeys({ key }, { fail() }, { fail() })
        assertSame(key, keys.existing())
        assertSame(key, keys.forSave())
    }

    @Test fun restoreNeverCreatesAReplacement() {
        val keys = AccountKeys({ null }, { fail() }, { fail() })
        assertThrows(IllegalStateException::class.java) { keys.existing() }
    }

    @Test fun lookupFailureDoesNotAuthorizeReplacement() {
        val keys = AccountKeys({ throw ProviderException() }, { fail() }, { fail() })
        assertThrows(ProviderException::class.java) { keys.forSave() }
    }

    @Test fun providerCanFailAfterPersistingTheKey() {
        var saved: SecretKey? = null
        val keys = AccountKeys({ saved }, { saved = key; throw ProviderException() }, { fail() })
        assertSame(key, keys.forSave())
    }

    @Test fun importOnGenerationFailureOnlyOnceAndReadAfterRestart() {
        var saved: SecretKey? = null
        var attempts = 0
        val keys = AccountKeys({ saved }, { attempts++; throw ProviderException() }, { saved = key })
        assertSame(key, keys.forSave())
        assertSame(key, keys.forSave())
        assertEquals(1, attempts)
        assertSame(key, AccountKeys({ saved }, { fail() }, { fail() }).existing())
    }

    @Test fun providerCanFailAfterImportingTheKey() {
        var saved: SecretKey? = null
        val keys = AccountKeys({ saved }, { throw ProviderException() }, {
            saved = key
            throw java.security.KeyStoreException()
        })
        assertSame(key, keys.forSave())
    }

    @Test fun lookupErrorAfterImportDoesNotPermitChangingStorageMode() {
        var imported = false
        val keys = AccountKeys({ if (imported) throw ProviderException() else null },
            { throw ProviderException() }, { imported = true; throw java.security.KeyStoreException() })
        assertThrows(ProviderException::class.java) { keys.forSave() }
    }

    @Test fun failedImportCannotReturnAnInMemoryKeyOrLeakMessages() {
        val keys = AccountKeys({ null }, { throw ProviderException("secret") }, { error("secret") })
        val error = assertThrows(AesProvisionFailure::class.java) { keys.forSave() }
        assertFalse(error.message!!.contains("secret"))
        assertNull(error.cause)
        assertThrows(IllegalStateException::class.java) {
            AccountKeys({ null }, { throw ProviderException() }, {}).forSave()
        }
    }
}
