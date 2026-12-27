package com.indexium.linux.core

import java.awt.Color
import java.awt.Image
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Reading, shrinking and writing pictures. */
object Pictures {
	/** A picture claiming more pixels than this is refused before it is read. */
	private const val MAX_PIXELS = 120_000_000L

	/** JPEG, PNG, GIF or BMP data as a picture, or null when it isn't one. */
	fun decode(bytes: ByteArray): BufferedImage? = try {
		ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
			val r = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
			try {
				r.input = input
				if (r.getWidth(0).toLong() * r.getHeight(0) > MAX_PIXELS) null else r.read(0)
			} finally { r.dispose() }
		}
	} catch (_: Exception) { null }

	/** A picture file, turned the right way up. */
	fun load(f: File): BufferedImage {
		val bytes = f.readBytes()
		val im = decode(bytes) ?: throw IOException("${f.name} is not a picture Indexium can read (JPEG, PNG, GIF or BMP)")
		return turn(im, orientation(bytes))
	}

	fun png(im: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(im, "png", it) }.toByteArray()

	/** JPEG on white, at most [max] pixels on its long side. */
	fun jpeg(im: BufferedImage, max: Int = 1600, quality: Float = 0.86f): ByteArray {
		val s = minOf(1.0, max.toDouble() / maxOf(im.width, im.height))
		val w = maxOf(1, (im.width * s).toInt())
		val h = maxOf(1, (im.height * s).toInt())
		val flat = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
		val g = flat.createGraphics()
		g.color = Color.WHITE
		g.fillRect(0, 0, w, h)
		if (s < 1) g.drawImage(im.getScaledInstance(w, h, Image.SCALE_AREA_AVERAGING), 0, 0, null) else g.drawImage(im, 0, 0, null)
		g.dispose()
		val out = ByteArrayOutputStream()
		val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
		ImageIO.createImageOutputStream(out).use { o ->
			writer.output = o
			val p = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality }
			writer.write(null, IIOImage(flat, null, null), p)
		}
		writer.dispose()
		return out.toByteArray()
	}

	/** Makes large pictures smaller before they go into a PDF. */
	fun shrink(bytes: ByteArray): ByteArray {
		if (bytes.size < 350 * 1024) return bytes
		val im = decode(bytes) ?: return bytes
		if (maxOf(im.width, im.height) <= 1600) return bytes
		return jpeg(im, 1600, 0.82f).takeIf { it.size < bytes.size } ?: bytes
	}

	private fun turn(im: BufferedImage, orientation: Int): BufferedImage {
		val quarter = when (orientation) { 6 -> 1; 3 -> 2; 8 -> 3; else -> return im }
		val swap = quarter != 2
		val out = BufferedImage(if (swap) im.height else im.width, if (swap) im.width else im.height, BufferedImage.TYPE_INT_ARGB)
		val at = AffineTransform.getTranslateInstance(out.width / 2.0, out.height / 2.0)
		at.quadrantRotate(quarter)
		at.translate(-im.width / 2.0, -im.height / 2.0)
		val g = out.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
		g.drawImage(im, at, null)
		g.dispose()
		return out
	}

	/** The EXIF orientation of a JPEG (1 when there is none): which way up the camera was. */
	internal fun orientation(b: ByteArray): Int {
		try {
			val d = ByteBuffer.wrap(b)
			if (d.getShort(0) != 0xFFD8.toShort()) return 1
			var i = 2
			while (i + 4 < b.size && b[i] == 0xFF.toByte()) {
				val marker = b[i + 1].toInt() and 255
				val size = d.getShort(i + 2).toInt() and 0xFFFF
				if (marker == 0xE1 && String(b, i + 4, 4, Charsets.ISO_8859_1) == "Exif") {
					val t = i + 10
					d.order(if (b[t] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
					val dir = t + d.getInt(t + 4)
					for (k in 0 until (d.getShort(dir).toInt() and 0xFFFF)) {
						val e = dir + 2 + k * 12
						if (d.getShort(e).toInt() == 0x0112) return d.getShort(e + 8).toInt()
					}
					return 1
				}
				if (marker == 0xDA) return 1
				i += 2 + size
			}
		} catch (_: IndexOutOfBoundsException) { }
		return 1
	}
}
