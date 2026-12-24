package io.embrace.android.embracesdk.internal.instrumentation.network

/**
 * An RSA key pair for tests that encrypt a captured network body and decrypt it again.
 */
internal object NetworkBodyTestKeys {
    const val PUBLIC_KEY: String =
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuAZAv5tzK9Ab/DsVpNaY\n" +
            "iuslKQsOHjz4N4haZLT8VaVIrlVjtkd5nPrVgEKStQf6PKnQ+1C0Tp069b6aPUkG\n" +
            "22UL96nCKQ1eCIwRUT+Da7ac2YVuL21+HTs1KxLEWgN7qGy1uYNonrpsiY3XqzDv\n" +
            "YMo65oFzbBV+yctuGHDFaulULJiLL8cE3/Rg3T0RfHK+C5/PqC8FBj6kn3FP9FZJ\n" +
            "M4cty3nzbNWknj8r7+ikmOwma6CHEZz2u1gwPhIchNxNKuUF+4vxcBre9V/96LYO\n" +
            "jSOGSDJmJN6ehUJjUpu7YSuGCki8YoLHAyoD/mYy7N/hYSeZwHiNjM+r44lZHNQT\n" +
            "pwIDAQAB"

    const val PRIVATE_KEY: String =
        "MIIEvwIBADANBgkqhkiG9w0BAQEFAASCBKkwggSlAgEAAoIBAQC4BkC/m3Mr0Bv8\n" +
            "OxWk1piK6yUpCw4ePPg3iFpktPxVpUiuVWO2R3mc+tWAQpK1B/o8qdD7ULROnTr1\n" +
            "vpo9SQbbZQv3qcIpDV4IjBFRP4NrtpzZhW4vbX4dOzUrEsRaA3uobLW5g2ieumyJ\n" +
            "jderMO9gyjrmgXNsFX7Jy24YcMVq6VQsmIsvxwTf9GDdPRF8cr4Ln8+oLwUGPqSf\n" +
            "cU/0Vkkzhy3LefNs1aSePyvv6KSY7CZroIcRnPa7WDA+EhyE3E0q5QX7i/FwGt71\n" +
            "X/3otg6NI4ZIMmYk3p6FQmNSm7thK4YKSLxigscDKgP+ZjLs3+FhJ5nAeI2Mz6vj\n" +
            "iVkc1BOnAgMBAAECggEBAI/zDDkV31yZWRrQGRktaHvafuIBLNUIel3uQk9ep7hT\n" +
            "J2x/jRUsCfx61gGTkfEcQWmsqLW+Jp0MLu/GXh6sfjmmbFsaJrA4LaNf9bfph+L9\n" +
            "IOqijlN5QdqZ0vhToNaMvPE9wFVSbscjKv3av6bBC69Z4gMnpeMZWWl+wStLI5KB\n" +
            "iH9dMJrWFrBJFPk8B86J84ozAXRiqvl9dlgFZOObcz89X6RqYXXXz9j4Nl4SvqWI\n" +
            "b87Ih5YZye/QirHHEO6Qxupku5Jmj23XARmVOBqdOxLlq81+sy4vb1hCN3OZTanj\n" +
            "vVkzfzVn5rmyoP9P/6ame/TkB7wO+AwmjtwQTryvfTkCgYEA5EXOjiIY0hWwKNGl\n" +
            "KQx5Bc3hQ4bdO/eisoloyVqzXTWUxDAea7pSLw+pQrmvPzOJm8vI8mOjyVJuxVg7\n" +
            "9Ef0HHAk4gHEdtBNhN9JDIF5bl2ibcs03WTEReIY+pByf+sY9hUIl98iZBgTZRsx\n" +
            "p3qO7SqDZgdbQJZ5xMTnML2dGX0CgYEAzmCJOIrz9QvvK6ymHqVPGI2cNnO0SyQh\n" +
            "MTvFjmZ1rhUGRyREw7wnqETIsydta+LrjkxyQKh5NGSXAngB1pLMpd1sXLAjFWQH\n" +
            "5yJgnvqO4LukhGaBo1oqDHSiDXC3Nzh70pBRyH7YwgeSB89Ctj+8GZL6sGoThwr8\n" +
            "fwsuqlJuCvMCgYEApC0svP76+QYON51oexh0Zl9Hd4ikzz9wrZW0XrU0MYKa52tw\n" +
            "Rayw9RX/d3US/JK1ku7DLMnK/72g26B1JmElydpCPKZmxclVJ45r/GmWi3EepHa1\n" +
            "I9IYc+aEbpm7MBNHVZ2VG52pH3JNaLdhRAIaj6q27Ie38sEG/SVc3apSNgUCgYBT\n" +
            "DijLV6icmuPzOLVWKgMuB3extlj90JmHHd4A1B1SJOX05ZTDDUsMfjojV5/Cxn00\n" +
            "NHHasbKtsjnP5Yof186Chh0hJEXKSwqfK4elE4NC0GGCY1qS6it3/cxmClHB6Hp0\n" +
            "oF45iUskszVC7VeUzwudYzh+nQIk2/gIDPEH3MqqnwKBgQDKw24duFQKSvRm5SM9\n" +
            "oqZl6DGPKKqStqE1JkmNVAl+aJxPAkGWoC9nXT88uknt1c1LUN0dPmEtdzMJ3/0E\n" +
            "D0SyaJTo3L9OyEfDYFxIEt9AFLspgSH/5xAPbnqQpsKZAqU1izdtkS4BxWysFpsg\n" +
            "80h/EzNz5t3FSxb59PDwM/zPMQ=="
}
