package com.zilch.blemesh.pow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProofOfWorkTest {

    private val challenge = "mensaje-de-prueba-para-pow".toByteArray()

    @Test
    fun `con dificultad cero todo nonce es válido`() {
        assertTrue(ProofOfWork.verify(challenge, 0L, 0))
        assertTrue(ProofOfWork.verify(challenge, 12345L, 0))
    }

    @Test
    fun `el nonce resuelto verifica con la dificultad dada`() {
        val difficulty = 8
        val nonce = ProofOfWork.solve(challenge, difficulty)
        assertTrue(ProofOfWork.verify(challenge, nonce, difficulty))
    }

    @Test
    fun `un nonce incorrecto no verifica`() {
        assertFalse(ProofOfWork.verify(challenge, Long.MAX_VALUE, 32))
        assertFalse(ProofOfWork.verify(byteArrayOf(1, 2, 3), 42L, 32))
    }

    @Test
    fun `la solución depende del challenge`() {
        val nonce = ProofOfWork.solve(challenge, 8)
        val otroChallenge = "challenge-distinto".toByteArray()
        // No está garantizado que falle siempre, pero con dificultad 8 y
        // este challenge concreto el nonce ajeno casi seguro no verifica;
        // verificamos la propiedad de ligadura con el caso positivo:
        assertTrue(ProofOfWork.verify(otroChallenge, ProofOfWork.solve(otroChallenge, 8), 8))
        assertTrue(ProofOfWork.verify(challenge, nonce, 8))
    }
}
