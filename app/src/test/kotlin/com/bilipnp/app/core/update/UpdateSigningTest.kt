package com.bilipnp.app.core.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class UpdateSigningTest {

    @Test
    fun `ecdsa sha256 signature verifies exact payload and rejects tampering`() {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pub = Base64.getEncoder().encodeToString(kp.public.encoded)
        val payload = """{"schema":1,"versionCode":15,"channel":"stable"}"""
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private)
            update(payload.toByteArray(Charsets.UTF_8))
        }
        val sig = Base64.getEncoder().encodeToString(signer.sign())
        assertTrue(UpdateSigning.verify(pub, payload, sig))
        assertTrue(UpdateSigning.verify(pub, payload, "  $sig\n"))
        assertFalse(UpdateSigning.verify(pub, "$payload ", sig))
        assertFalse(UpdateSigning.verify(pub, payload, null))
        assertFalse(UpdateSigning.verify(pub, payload, "not-base64"))
        assertFalse(UpdateSigning.verify(pub, payload, "A".repeat(600)))
    }

    @Test
    fun `offline python signature verifies with pinned public key`() {
        val decoder = Base64.getDecoder()
        val payload = String(decoder.decode(PAYLOAD_B64), Charsets.UTF_8)
        val sig = String(decoder.decode(SIG_B64), Charsets.UTF_8).trim()
        assertTrue(UpdateSigning.verifyPinned(payload, sig))
        assertTrue(UpdateFeed.parseVerified(payload, sig) != null)
    }

    private companion object {
        const val PAYLOAD_B64 = "ewogICJzY2hlbWEiOiAxLAogICJjaGFubmVsIjogInN0YWJsZSIsCiAgInZlcnNpb25OYW1lIjogIjEuNy4xIiwKICAidmVyc2lvbkNvZGUiOiAxNSwKICAicHVibGlzaGVkQXQiOiAiMjAyNi0xMi0yNSIsCiAgIm5vdGVzIjogIjEuNy4xICgxNSkg5L+u5aSN6buY6K6k5YCN6YCf5LiN55Sf5pWI5LiO5qih5Z2X6I+c5Y2V44CM6YeN5ZCv5ZOU5ZOp5ZOU5ZOp44CN5ZCO6YWN572u6KKr6YeN572u44CB6YeN5ZCv5ZCO5Zue5LiN5p2l55qE6Zeu6aKY77yM5bm26KGl5LiK6KOF5omuIHppcCDnprvnur/lr7zlhaXkuI7pppbpobXmjInml7bplb/ov4fmu6TjgIIiLAogICJjaGFuZ2VzIjogWwogICAgIuS/ruWkjeOAjOm7mOiupOWAjemAn+OAjeiuvue9ruS4jeeUn+aViO+8muaUueaMguaSreaUvuWZqOWAjemAn+euoeeQhuWZqOaehOmAoOWQjue9ruWGmeWFpeW4uOmpu+WAjemAnyIsCiAgICAi44CM6buY6K6k5YCN6YCf44CN44CM6ZW/5oyJ5Yqg6YCf5YCN6YCf44CN5bm25YWl44CM5pKt5pS+5Zmo44CN6aG15ZCM5LiA5byg5Y2h77yM5LiN5YaN5Y2V54us5Y2g5LiA5bygIiwKICAgICLkv67lpI3mqKHlnZfoj5zljZXjgIzph43lkK/lk5Tlk6nlk5Tlk6njgI3lkI7miYDmnInphY3nva7mgaLlpI3pu5jorqTvvIjlrr/kuLvov5vnqIvor6/or7vmqKHlnZfnp4HmnInphY3nva7nm67lvZXvvIzlhpnlhaXku47mnKrokL3nm5jvvIkiLAogICAgIuS/ruWkjeOAjOmHjeaWsOaJk+W8gOOAjeWQjiBCIOermeWPqumAgOWHuuS4jeWbnuadpe+8iEFuZHJvaWQgMTYvMTcg5ZCO5Y+w5ZCv5Yqo6ZmQ5Yi2ICsg6Z2e57K+56Gu6Ze56ZKf5bu26L+f77yJIiwKICAgICLmlrDlop7oo4Xmia7jgIzlr7zlhaUgemlw44CN77ya6YCJ5LiA5Lu95Li76aKYIHppcCDnprvnur/op6PljovljbPnlKjvvIzkuI3ogZTnvZEiLAogICAgIuS/ruWkjemmlumhteOAjOaMieaXtumVv+i/h+a7pOOAjeWkseaViO+8iDkuMjUg55qE5pKt5pS+5Y+C5pWw5rKh5pyJIGR1cmF0aW9uIOWtl+aute+8jOaUueivuyBmYWtlRHVyYXRpb27vvIkiLAogICAgIuS/ruWkjeWcqOaooeWdlyBBcHAg5YaF5omT5byA5paH5Lu26YCJ5oup5Zmo5ZCO57uT5p6c5peg5Lq65o6l5pS244CB6YCJ5a6M5rKh5Y+N5bqUIgogIF0sCiAgImRvd25sb2FkIjogewogICAgInVybCI6ICJodHRwczovL2dpdGh1Yi5jb20vQW5nQmFuZzg1Mi9CaWxpTlAvcmVsZWFzZXMvZG93bmxvYWQvdjEuNy4xL0JpbGlOUC0xLjcuMS5hcGsiLAogICAgInNoYTI1NiI6ICI1YmQxYTRhNmU0OTkwNmQzYTlhODA1NmNhZGQ5YTJlYWNmMjIzOGZlODRhMDc4NTJkNmNjOTk5MWI2NTMwZGY3IgogIH0sCiAgImhvbWUiOiAiaHR0cHM6Ly9naXRodWIuY29tL0FuZ0Jhbmc4NTIvQmlsaU5QIgp9Cg=="
        const val SIG_B64 = "TUVVQ0lRRFd1MTF0KzJYTDBQTjB0aFJnbldnK2VxSUVZS0YxSnRNblMwMjZTakd2K2dJZ2JRNzNVMEV3Zk1FMFZtK0J6WHVpUnF6TGRTai82SExEdzJ3aENKWDE5Vms9DQo="
    }
}
