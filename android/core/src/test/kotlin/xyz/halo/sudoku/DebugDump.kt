package xyz.halo.sudoku

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import xyz.halo.sudoku.vision.Blobs
import xyz.halo.sudoku.vision.GridFinder
import xyz.halo.sudoku.vision.Gray
import kotlin.math.max
import kotlin.math.min

/** Writes what the grid finder saw for each real photo to build/debug, for looking at by eye. */
class DebugDump {
    private fun save(g: Gray, f: File) {
        val img = BufferedImage(g.w, g.h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until g.h) for (x in 0 until g.w) { val v = g[x, y]; img.setRGB(x, y, (v shl 16) or (v shl 8) or v) }
        ImageIO.write(img, "png", f)
    }

    @Test fun dump() {
        val dir = File("build/debug").apply { mkdirs() }
        for (p in RealPhotosTest.PHOTOS) {
            val photo = RealPhotosTest.load(p.file)
            val img = photo.scaledTo(800)
            val ink = Blobs.dilate(img.adaptiveInk(radius = max(5, min(img.w, img.h) / 40), c = 10), img.w, img.h)
            val minSide = min(img.w, img.h) * 0.2
            val cands = Blobs.find(ink, img.w, img.h).filter { it.width >= minSide && it.height >= minSide }
                .sortedByDescending { it.width * it.height }.take(6)
            println("${p.file} ${img.w}x${img.h}: " + cands.joinToString(" | ") { b ->
                "bbox ${b.minX},${b.minY}-${b.maxX},${b.maxY} fill %.2f grid %.2f".format(
                    b.count.toDouble() / (b.width * b.height), GridFinder.gridness(img, listOf(b.tl, b.tr, b.br, b.bl)))
            })
            val inkImg = Gray(img.w, img.h, IntArray(img.w * img.h) { if (ink[it]) 0 else 255 })
            save(inkImg, File(dir, p.file.substringBefore('.') + "_ink.png"))
            GridFinder.find(photo)?.let { save(it.warped, File(dir, p.file.substringBefore('.') + "_warped.png")) }
        }
    }
}
