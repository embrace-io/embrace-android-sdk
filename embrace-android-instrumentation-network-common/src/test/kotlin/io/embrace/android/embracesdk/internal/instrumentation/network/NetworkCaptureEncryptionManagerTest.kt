package io.embrace.android.embracesdk.internal.instrumentation.network

import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.IllegalBlockSizeException

internal class NetworkCaptureEncryptionManagerTest {

    private lateinit var networkCaptureEncryptionManager: NetworkCaptureEncryptionManager

    @Before
    fun setup() {
        networkCaptureEncryptionManager = jvmEncryptionManager()
    }

    @Test
    fun `test encrypt and decrypt correctly`() {
        val textToEncrypt = "text to encrypt"
        val encryptedText =
            checkNotNull(networkCaptureEncryptionManager.encrypt(textToEncrypt, NetworkBodyTestKeys.PUBLIC_KEY))

        assertEquals(textToEncrypt, decrypt(encryptedText))
    }

    @Test
    fun `test encrypt exception`() {
        val textToEncrypt = "text to encrypt"
        val encryptedText = networkCaptureEncryptionManager.encrypt(textToEncrypt, "12345")

        Assert.assertEquals(encryptedText, null)
    }

    @Test
    fun `cipher failure returns null and reports the error`() {
        val errors = mutableListOf<Throwable>()
        val encryptedText = networkCaptureEncryptionManager.encrypt("a".repeat(100), smallPublicKey()) { errors.add(it) }
        assertNull(encryptedText)
        assertTrue(errors.single() is IllegalBlockSizeException)
    }

    @Test
    fun `invalid key returns null and reports the error`() {
        val errors = mutableListOf<Throwable>()
        val encryptedText = networkCaptureEncryptionManager.encrypt("text to encrypt", "12345") { errors.add(it) }
        assertNull(encryptedText)
        assertEquals(1, errors.size)
    }

    /**
     * A 512-bit key can only encrypt 53 bytes per block, so the 245-byte blocks used by the manager fail.
     */
    private fun smallPublicKey(): String {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(512) }.generateKeyPair()
        return Base64.getMimeEncoder().encodeToString(keyPair.public.encoded)
    }

    @Test
    fun `test encrypt and decrypt long payload correctly`() {
        val encryptedText =
            checkNotNull(networkCaptureEncryptionManager.encrypt(encryptedPayload, NetworkBodyTestKeys.PUBLIC_KEY))

        assertNotNull(decrypt(encryptedText))
    }

    private fun decrypt(data: String): String? {
        val privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(NetworkBodyTestKeys.PRIVATE_KEY)))
        return networkCaptureEncryptionManager.decrypt(data, privateKey)
    }

    private val encryptedPayload =
        "onilxHAND1nF2t21dktOG16FeLzICtqwSeW9IM5X4sFnuM+ixvI0mGGTuXzCTFAmISh+H0zwQte9\n" +
            "OC3/+FilKZuLWGTxVHulaExzMj8tjRk6+gelfFyA+V9jaad7MQUfQGMFbs7GTVX3RbLgJtmp7giF" +
            "\nThSOHmbYEw5l0C2IuHBF6O/xEIsdlMEce2fVHp8iU29KCXr8OyH5tBbXM5yb9jIqbolIiyOk2rIR" +
            "\nclh/wPRQ4pUDxyLefJcnHSEh24Fj/7X3K2PvmQaKsVHMkrrVj6wc/bmrIVWCdrB54Hl+3GiJFWPi" +
            "\nkTCUvBBwv8HkJP/CL3rzHf+KoilQ9DgocRUO5lSmoFyb7I+Z7iSPz7ybpW93N/b+VJ5hau+3aVUD" +
            "\nH1A9fkegMXlGxJRPoJ0qT5b8zMKewBk5KAYVMpAIaXCEiAgJmiYvbquCsJ6aVHWFDgGqiEw7HcJB" +
            "\nBj3INb6NVw6SY+hsLwKv3XIVwxZd+38ofUrtj1ZnH1KvxnvRFHc+aL40VneTxct0Oei4Do+dZENJ" +
            "\ngSpd0d3FYJbrfjytS5ghQUcXlZUWNk787rb6NFxb3a3qtmB/bWZT15BR+vmdMSg6Xe5i//nJXT68" +
            "\n134V+JdBOLxvKZ+6CqBoqSlor+rnT6lIaN9ZlPmjLKgXoAw73IxzgttpabQ+MvY4Tz6V9lCG6AsV" +
            "\ngw0+D64mrhBIETXo7y2RwH3/s0VRVIbKDdFmmHDMczPLkpI5ucDSdZvwzWl1CJea1o9lnPTHzgXt" +
            "\nHBRcfom9k7q8BpYzF1RNhgBjMtPQbA5Cia5hZ3ZqBfA1fuWCc27hDR8zNoRcaAl9ldxKmqruhKKX" +
            "\nfa5+GWuteSrA0x3mC58yEKHtN0prRj9x7DQ1UGqMktqcep9JsL9BkQ7NqWyyg6ID4ZIarwaL1Ivr" +
            "\nQqTPVzvr8ZJ8ZQkbDsu570EDUvPC6ZFKZbsq+SyYd9EXJeftmhC7qFoXKzV1Ii8Sm3kL4PveM7/T" +
            "\nBRonOlkj6wpwL0Uk/aViv3iCRDeGwgesg0tCMws7sidn8GXMwM18o0+eF0qb7bKlH6yYYK4iWlrI" +
            "\nPD2Bp9gb8gwrbSI2injJeG+jrUx7bT0dYJ+crHtqBJ/kY+b6OfzvXP6DxuKN+DEn71nOOO6FEEp2" +
            "\nsdMqOkEfM0/1Vi/3pBL7oauMHhERXo/SJ+sT+MOCj18dtHHtXF0UZ0o8BLYvpQ0KR54iaj03ffuN" +
            "\ndQk+uAysGdeXQZLq76U3bVyhRjvnivNt085qUMG1Gw672+A74ABCfq8q0nNoTPQPO9DaVc2ddYt1" +
            "\nfcwf3bUcfJoy44zX00is5RJMDhbtxLs+8UP+IXslhaY3KE0WBI3tZTUNoYQy5WuCNrEhPve0obb8" +
            "\nobMx+d4+0wLJ2cpXPZDyBRY0f8thYGjkblObAw8hq5Jt2ubat5Q1wS3Hlpm46VCcmT992iwYHPkq" +
            "\nrNJw3cB5tai384+c6nFFLQPjEAEiUm8KOpMPgbojfR+DEKmBUfBy248VgKfTOgyxCwtPUTflEJNR" +
            "\nofRMYqqDQy2KdIaORtc6dUozwK2ReJNT2Ha+W3idcNgTbug89TavGwomowqmcM8B6qfxB7Tmz5YA" +
            "\nRdGXGfTK7YNf8/t3CEexJ+XGyhAXirBI8VklW15MIALspTy7y24TvvaINS6+W2bzAa4Rut6fYklI" +
            "\nDh8sATxOCK4aRVZoShhbIJLBGkexdOF72kY+6HtDd5/oBtM3H7Smxjku2Q+VaELspi1Pe0xZlCSe" +
            "\nmej/Yux36VzftCCfzKl/JfDV+jgIC315pp6JQLEw3ushK0vHVtasrbu2O209victMjRhJ5LFZccl" +
            "\nnAhvyDMuuPzgwIiljfHLa4JhQj9MHe8cOBEsRRY+NnFvdbgXASTLc+fXEZt2eGtOMNSF03Fdw3s6" +
            "\nCp4isGCX8eL0RVLENMFJVhCC+NxWLZMgUi4rWqsQp5Hm5GrrdmAbSlEMhAtHezKszsS+Ch45kGPO" +
            "\nqEJHl1jfSO7NR6o2ecZUND7z1UEXCOJuLYVZxBe1q+n2Uh5FNY3uh3+xKPa6zNILr0Ew8/92mFdL" +
            "\nIExHmCZLnbVbL1yLva54t2CZrmRMBI7JkRo2xogL4COSL0XVmTddUxtpjMnHPXADnlM7Q38Xa83h" +
            "\nUpHOBHQTpHy0l7+qROeTE5pvw7v3vxoczl+VCy2GUabF2WgfjrPmooNZkgWfiKMf9kjSIVw2OCDA" +
            "\nAzSYGgdgENmsf8tEY6W7ff775EvtbR58+V/HosSWu6B5n+K8PIWU/GMyX36CevUVtQPUmyso/" +
            "\nSBjTwoK/Jezjun1cnbxcYFv62l0wv20mG+HSaSGofKb1CarM6pOzxSwvD2VxaBNleiyyXXp8MzGI" +
            "\nmJuhjVRmqfN3AUCiLK4D6SJz+bGHq5U2dw==\n"
}
