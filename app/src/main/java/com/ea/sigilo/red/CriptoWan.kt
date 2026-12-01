package com.ea.sigilo.red

import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class TransferenciaCanceladaException : IOException("Sincronización cancelada por el usuario.")

/**
 * Primitivas criptográficas para la vinculación por código temporal de 6 dígitos,
 * autenticación HMAC-SHA256 anti-replay y cifrado por bloques AES-256-GCM (64 KB)
 * sobre conexiones directas por Internet.
 */
object CriptoWan {

    private const val TAMANO_BLOQUE_ARCHIVO = 64 * 1024 // 64 KB
    private const val VENTANA_REPLAY_MS = 10L * 60_000L

    private val random = SecureRandom()

    fun generarCodigo6Digitos(): String {
        val numero = random.nextInt(1_000_000)
        return String.format("%06d", numero)
    }

    fun generarBytesAleatorios(tamano: Int): ByteArray {
        return ByteArray(tamano).also { random.nextBytes(it) }
    }

    fun generarClaveCompartidaBase64(): String {
        return Base64.encodeToString(generarBytesAleatorios(32), Base64.NO_WRAP)
    }

    fun generarTokenHex(bytes: Int = 16): String {
        return generarBytesAleatorios(bytes).joinToString("") { "%02x".format(it) }
    }

    fun decodificarBase64(texto: String): ByteArray = Base64.decode(texto, Base64.NO_WRAP)

    fun codificarBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    /**
     * Deriva una clave temporal AES-256 a partir del código de vinculación de 6 dígitos y una sal aleatoria.
     */
    fun derivarClaveVinculacion(codigo6: String, sal: ByteArray): ByteArray {
        val limpio = codigo6.filter { it.isDigit() }
        val spec = PBEKeySpec(limpio.toCharArray(), sal, 20_000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Calcula HMAC-SHA256 en Base64 para autenticar solicitudes entre dispositivos de confianza.
     */
    fun calcularHmac(claveBytes: ByteArray, mensaje: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(claveBytes, "HmacSHA256"))
        val firma = mac.doFinal(mensaje.toByteArray(Charsets.UTF_8))
        return codificarBase64(firma)
    }

    fun verificarHmac(claveBytes: ByteArray, mensaje: String, firmaBase64: String): Boolean {
        return try {
            val esperada = decodificarBase64(calcularHmac(claveBytes, mensaje))
            val recibida = decodificarBase64(firmaBase64)
            MessageDigest.isEqual(esperada, recibida)
        } catch (_: Exception) {
            false
        }
    }

    fun esTimestampValido(timestampMs: Long): Boolean {
        val diff = kotlin.math.abs(System.currentTimeMillis() - timestampMs)
        return diff <= VENTANA_REPLAY_MS
    }

    /**
     * Cifra un bloque pequeño (ej. la clave compartida durante la vinculación) con AES-256-GCM.
     * Formato: [12 bytes IV][ciphertext + tag].
     */
    fun cifrarBloqueGcm(claveBytes: ByteArray, datos: ByteArray): ByteArray {
        val iv = generarBytesAleatorios(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(claveBytes, "AES"), GCMParameterSpec(128, iv))
        val cifrado = cipher.doFinal(datos)
        val salida = ByteArray(iv.size + cifrado.size)
        System.arraycopy(iv, 0, salida, 0, iv.size)
        System.arraycopy(cifrado, 0, salida, iv.size, cifrado.size)
        return salida
    }

    fun descifrarBloqueGcm(claveBytes: ByteArray, paquete: ByteArray): ByteArray {
        require(paquete.size > 12) { "Paquete cifrado incompleto." }
        val iv = paquete.copyOfRange(0, 12)
        val cifrado = paquete.copyOfRange(12, paquete.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(claveBytes, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(cifrado)
    }

    /**
     * Envía un flujo de archivo de cualquier tamaño cifrado por bloques de 64 KB con AES-256-GCM.
     * Formato en red: [12 bytes IV base] + repetido([4 bytes longitud bloque cifrado][bloque]) + [int 0].
     */
    fun enviarFlujoCifrado(
        salida: DataOutputStream,
        entradaArchivo: InputStream,
        claveBytes: ByteArray,
        estaCancelado: () -> Boolean = { false },
        alAvanzarBytes: ((Long) -> Unit)? = null
    ): Long {
        if (estaCancelado()) throw TransferenciaCanceladaException()
        val ivBase = generarBytesAleatorios(12)
        salida.write(ivBase)

        val keySpec = SecretKeySpec(claveBytes, "AES")
        val buffer = ByteArray(TAMANO_BLOQUE_ARCHIVO)
        var indiceBloque = 0L
        var totalBytesPlanos = 0L

        while (true) {
            if (estaCancelado()) throw TransferenciaCanceladaException()
            val leidos = entradaArchivo.read(buffer)
            if (leidos == -1) break
            if (leidos == 0) continue

            val ivBloque = derivarIvBloque(ivBase, indiceBloque)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, ivBloque))
            cipher.updateAAD(longABytes(indiceBloque))
            val cifrado = cipher.doFinal(buffer, 0, leidos)

            salida.writeInt(cifrado.size)
            salida.write(cifrado)
            totalBytesPlanos += leidos
            indiceBloque++
            alAvanzarBytes?.invoke(totalBytesPlanos)
        }

        if (estaCancelado()) throw TransferenciaCanceladaException()
        salida.writeInt(0)
        salida.flush()
        return totalBytesPlanos
    }

    /**
     * Recibe y descifra un flujo por bloques AES-256-GCM verificando la autenticidad de cada bloque.
     */
    fun recibirFlujoCifrado(
        entrada: DataInputStream,
        salidaArchivo: OutputStream,
        claveBytes: ByteArray
    ): Long {
        val ivBase = ByteArray(12)
        entrada.readFully(ivBase)

        val keySpec = SecretKeySpec(claveBytes, "AES")
        var indiceBloque = 0L
        var totalBytes = 0L

        while (true) {
            val len = entrada.readInt()
            if (len == 0) break
            require(len in 1..(TAMANO_BLOQUE_ARCHIVO + 1024)) { "Tamaño de bloque inválido: $len" }

            val cifrado = ByteArray(len)
            entrada.readFully(cifrado)

            val ivBloque = derivarIvBloque(ivBase, indiceBloque)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, ivBloque))
            cipher.updateAAD(longABytes(indiceBloque))
            val plano = cipher.doFinal(cifrado)

            salidaArchivo.write(plano)
            totalBytes += plano.size
            indiceBloque++
        }
        salidaArchivo.flush()
        return totalBytes
    }

    private fun derivarIvBloque(ivBase: ByteArray, indice: Long): ByteArray {
        val iv = ivBase.copyOf()
        val contador = longABytes(indice)
        for (i in 0 until 8) {
            iv[4 + i] = (iv[4 + i].toInt() xor contador[i].toInt()).toByte()
        }
        return iv
    }

    private fun longABytes(valor: Long): ByteArray {
        return ByteBuffer.allocate(8).putLong(valor).array()
    }
}
