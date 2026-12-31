package com.gld.rtsp_camera

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.common.io.BaseEncoding
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

/** A console's private key never travels to the camera. Only the public key is approved. */
internal class ConsoleIdentity(private val keys: KeyPair) {
    val publicKey = base64.encode(keys.public.encoded)
    val code = fingerprint(publicKey)

    fun proof(challenge: String, nonce: String, line: String, body: ByteArray?): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keys.private)
        signature.updateRequest(challenge,nonce,line,body)
        return base64.encode(signature.sign())
    }

    companion object {
        private const val ALIAS = "rtsp.console.key.v1"
        private val base64 = BaseEncoding.base64()
        private val hex = BaseEncoding.base16()
        private val random = SecureRandom()
        private val p256Prefix = hex.decode("3059301306072A8648CE3D020106082A8648CE3D03010703420004")
        val token = Regex("[0-9a-f]{32}")
        fun randomToken(): String = hex.lowerCase().encode(ByteArray(16).also(random::nextBytes))

        val shared: ConsoleIdentity? by lazy {
            runCatching {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val key = store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
                val pair = if (key != null) KeyPair(key.certificate.publicKey,key.privateKey) else {
                    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore")
                    generator.initialize(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256).build())
                    generator.generateKeyPair()
                }
                ConsoleIdentity(pair)
            }.getOrNull()
        }

        fun parse(key: String): PublicKey? = runCatching {
            require(key.length == 124)
            val bytes = base64.decode(key)
            require(bytes.size == 91 && base64.encode(bytes) == key &&
                bytes.copyOf(p256Prefix.size).contentEquals(p256Prefix))
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
        }.getOrNull()

        fun fingerprint(key: String): String {
            val pub = parse(key) ?: return ""
            return hex.encode(MessageDigest.getInstance("SHA-256").digest(pub.encoded),0,4)
        }

        private fun Signature.updateRequest(challenge: String,nonce: String,line: String,body: ByteArray?) {
            update("RTSPCamera-1\n$challenge\n$nonce\n$line\n".toByteArray())
            if (body != null) update(body)
        }

        fun valid(key: PublicKey, proof: ConsoleProof, request: ControlRequest): Boolean = runCatching {
            require(proof.signature.length in 88..96)
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.updateRequest(proof.challenge,proof.nonce,request.line.removeSuffix(" HTTP/1.1"),request.body)
            verifier.verify(base64.decode(proof.signature))
        }.getOrDefault(false)
    }
}

internal data class ConsoleProof(val key: String = "", val challenge: String = "",
                                 val nonce: String = "",val signature: String = "")

/** A short overlap allows requests already in flight to finish during rotation. */
internal class ConsoleChallenge(val born: Double) {
    val value = ConsoleIdentity.randomToken()
    private val used = hashSetOf<String>()
    fun rotate(now: Double) = now - born >= 60_000 || used.size >= 2048
    fun accept(now: Double, key: PublicKey, request: ControlRequest): Boolean {
        val p = request.proof
        return now - born < 75_000 && p.challenge == value && used.size < 2048 &&
            ConsoleIdentity.token.matches(p.nonce) && p.nonce !in used &&
            ConsoleIdentity.valid(key,p,request) && used.add(p.nonce)
    }
}
