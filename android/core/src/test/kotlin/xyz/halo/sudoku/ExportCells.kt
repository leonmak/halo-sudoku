package xyz.halo.sudoku

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import xyz.halo.sudoku.vision.GridFinder

/** Writes each real photo's digit cells (as the app cuts them) with their true digits, for trying other readers. */
class ExportCells {
    @Test fun export() {
        val dir = File("build/cells").apply { deleteRecursively(); mkdirs() }
        val labels = StringBuilder()
        for (p in RealPhotosTest.PHOTOS.filter { it.knownHard == null }) {
            val f = GridFinder.find(RealPhotosTest.load(p.file)) ?: continue
            val c = GridFinder.CELL
            for (i in 0 until 81) {
                if (f.digits[i] == null || p.givens[i] == '0') continue
                val img = BufferedImage(c, c, BufferedImage.TYPE_INT_RGB)
                for (y in 0 until c) for (x in 0 until c) {
                    val v = f.warped[(i % 9) * c + x, (i / 9) * c + y]; img.setRGB(x, y, (v shl 16) or (v shl 8) or v)
                }
                val name = "${p.file.substringBefore('.')}_$i.png"
                ImageIO.write(img, "png", File(dir, name))
                val b = f.digits[i]!!
                labels.append("$name ${p.givens[i]} ${b.l - (i % 9) * c} ${b.t - (i / 9) * c} ${b.r - (i % 9) * c} ${b.b - (i / 9) * c}\n")
            }
        }
        File(dir, "labels.txt").writeText(labels.toString())
    }
}
