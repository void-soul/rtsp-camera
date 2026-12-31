package com.gld.rtsp_camera

import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.*
import org.junit.Test

class ConsoleTrustTest {
    private fun identity() = ConsoleIdentity(KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair())
    private val ip = "10.0.0.46"
    private val moved = "10.0.0.91"
    private val director = "GET /v1/director HTTP/1.1"

    @Test fun grantSurvivesAddressChangeOnlyWithAValidFreshProof() {
        val key = identity()
        val other = identity()
        val now = ConsoleClock.now()
        val raw = "$director\r\nX-Console-Key: ${key.publicKey}\r\n\r\n".toByteArray()
        val hello = ControlRequest.parse(raw,raw.size)!!
        assertEquals(8,key.code.length)
        assertEquals("",ConsoleIdentity.fingerprint("invalid"))
        val a = DirectorAccess
        try {
            assertNull(a.authorize(ip,hello).caller)
            assertEquals(key.publicKey,a.candidate(ip))
            a.configure(ip,key.publicKey)
            val token = a.authorize(moved,hello,now).challenge!!
            assertNull(a.authorize(ip,hello,now).caller)
            assertEquals("",a.authorize(ip,ControlRequest("GET /v1/recording HTTP/1.1",null),now).caller)
            val route = "PUT /v1/camera"
            val payload = """{"zoom":2}"""
            fun request(signer: ConsoleIdentity, challenge: String = token): ControlRequest {
                val nonce = ConsoleIdentity.randomToken()
                val sig = signer.proof(challenge,nonce,route,payload.toByteArray())
                val http = ("$route HTTP/1.1\r\nContent-Length: ${payload.length}\r\n" +
                    "X-Console-Nonce: $nonce\r\nX-Console-Signature: $sig\r\n" +
                    "X-Console-Challenge: $challenge\r\n\r\n$payload").toByteArray()
                assertNull(ControlRequest.parse(http,http.size-1))
                return ControlRequest.parse(http,http.size)!!
            }
            assertNull(a.authorize(ip,request(other),now).caller)
            val change = request(key)
            assertNull(a.authorize(ip,ControlRequest(change.line,byteArrayOf(1),proof=change.proof),now).caller)
            assertEquals(ip,a.authorize(moved,change,now).caller)
            assertNull(a.authorize(moved,change,now).caller)
            val next = a.authorize(ip,hello,now+61000).challenge!!
            assertNotEquals(token,next)
            assertEquals(ip,a.authorize(moved,request(key),now+62000).caller)
            assertNull(a.authorize(ip,request(key),now+76000).caller)
            val valid = request(key,next)
            a.configure("",key.publicKey)
            assertNull(a.authorize(moved,valid,now+76000).caller)
            a.configure(ip,key.publicKey)
            assertNull(a.authorize(ip,valid,now+76000).caller)
            a.configure("","")
            assertNull(a.authorize(moved,valid,now+76000).caller)
        } finally { a.configure("","") }
    }
}
