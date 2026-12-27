package com.indexium.linux.app

import com.indexium.linux.core.Pictures
import java.util.concurrent.TimeUnit
import java.util.Base64
import java.awt.Font
import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.FlatLightLaf
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridLayout
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.UIManager
import javax.swing.filechooser.FileFilter
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import javax.swing.JFileChooser

/** Asking for files and folders, and the clipboard. */
object Files {
	private val PICTURES = listOf(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp")

	fun choosePdfs(): List<File> = choose("Open PDFs", many = true) { it.endsWith(".pdf") }
	fun choosePictures(): List<File> = choose("Choose pictures", many = true) { n -> PICTURES.any(n::endsWith) }
	fun chooseAny(): List<File> = choose("Choose a file", many = false) { true }

	/** The system's file window comes from GTK. Without it Java shows a very old one, so then Java's own is used. */
	private val native by lazy { LIBRARIES.any { File(it, "libgtk-3.so.0").exists() } }
	private val LIBRARIES = listOf("/usr/lib/x86_64-linux-gnu", "/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu", "/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib")
	/** Where the last file came from. */
	private var last: File? = null

	/** Folders worth a button: home, and the Windows drives when running inside Windows. */
	private val places: List<File> get() = listOf(File(System.getProperty("user.home")), Places.documents) +
		(File("/mnt").listFiles { f -> f.name.length == 1 && f.canRead() && f.list()?.isNotEmpty() == true }?.sorted().orEmpty())

	private fun window(title: String, from: File?): JFileChooser {
		UIManager.put("defaultFont", Font(Font.SANS_SERIF, Font.PLAIN, 15))
		if (UIManager.getLookAndFeel() !is FlatLaf) if (dark) FlatDarkLaf.setup() else FlatLightLaf.setup()
		return JFileChooser(from ?: last ?: places.last { it.isDirectory }).apply {
			dialogTitle = title
			preferredSize = Dimension(900, 600)
			accessory = JPanel(GridLayout(0, 1, 0, 6)).apply {
				border = BorderFactory.createEmptyBorder(0, 12, 0, 0)
				for (p in places.filter { it.isDirectory }) add(JButton(if (p.parent == "/mnt") "Windows drive ${p.name.uppercase()}:" else if (p == Places.documents) "Documents" else "Home").apply {
					addActionListener { currentDirectory = p }
				})
			}.let { JPanel(BorderLayout()).apply { add(it, BorderLayout.NORTH) } }
		}
	}

	private fun JFileChooser.ask(save: Boolean = false): Boolean =
		((if (save) showSaveDialog(null) else showOpenDialog(null)) == JFileChooser.APPROVE_OPTION).also { if (it) last = currentDirectory }

	/** Whether the window is dark, for the file window to match. */
	var dark = false
		set(v) { if (field != v) { field = v; if (UIManager.getLookAndFeel() is FlatLaf) if (v) FlatDarkLaf.setup() else FlatLightLaf.setup() } }

	private fun choose(title: String, many: Boolean, fits: (String) -> Boolean): List<File> {
		if (!native) return window(title, null).run {
			isMultiSelectionEnabled = many
			isAcceptAllFileFilterUsed = false
			fileFilter = object : FileFilter() {
				override fun accept(f: File) = f.isDirectory || fits(f.name.lowercase())
				override fun getDescription() = if (fits("x.pdf") && !fits("x.png")) "PDFs" else if (fits("x.pdf")) "All files" else "Pictures"
			}
			if (!ask()) emptyList() else if (many) selectedFiles.toList() else listOf(selectedFile)
		}
		val d = FileDialog(null as Frame?, title, FileDialog.LOAD)
		d.isMultipleMode = many
		d.setFilenameFilter { _, name -> fits(name.lowercase()) }
		d.isVisible = true
		return d.files.toList()
	}

	/** Where to save, beginning in [folder]. Both windows ask before replacing a file. */
	fun saveTo(title: String, name: String, folder: File? = null): File? {
		if (!native) return window(title, folder).run {
			selectedFile = File(currentDirectory, name)
			while (ask(save = true)) {
				if (!selectedFile.exists() || JOptionPane.showConfirmDialog(null, "“${selectedFile.name}” is already there. Replace it?", title, JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) return selectedFile
			}
			null
		}
		val d = FileDialog(null as Frame?, title, FileDialog.SAVE)
		if (folder != null) d.directory = folder.path
		d.file = name
		d.isVisible = true
		return d.files.firstOrNull()
	}

	fun chooseFolder(title: String, from: File? = null): File? {
		// The system's own window can't pick folders from Java.
		return window(title, from?.takeIf { it.isDirectory }).run { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; if (ask()) selectedFile else null }
	}

	/** Moves a file to the wastebasket of the desktop. */
	fun trash(f: File) {
		// Inside a Flatpak XDG_DATA_HOME is the app's own folder, which the desktop's wastebasket does not show.
		val bin = File(System.getenv(if (System.getenv("FLATPAK_ID") != null) "HOST_XDG_DATA_HOME" else "XDG_DATA_HOME")?.takeIf { it.startsWith("/") } ?: (System.getProperty("user.home") + "/.local/share"), "Trash")
		val files = File(bin, "files").apply { mkdirs() }
		val info = File(bin, "info").apply { mkdirs() }
		val to = generateSequence(1) { it + 1 }.map { if (it == 1) f.name else "${f.nameWithoutExtension} $it.${f.extension}" }.first { !File(files, it).exists() && !File(info, "$it.trashinfo").exists() }
		File(info, "$to.trashinfo").writeText("[Trash Info]\nPath=${f.absoluteFile.toURI().rawPath}\nDeletionDate=${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)}\n")
		java.nio.file.Files.move(f.toPath(), File(files, to).toPath())
	}

	private val clipboard get() = Toolkit.getDefaultToolkit().systemClipboard

	fun copy(text: String) = clipboard.setContents(StringSelection(text), null)

	fun copy(picture: BufferedImage) = clipboard.setContents(object : Transferable {
		override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
		override fun isDataFlavorSupported(f: DataFlavor) = f == DataFlavor.imageFlavor
		override fun getTransferData(f: DataFlavor): Any = if (f == DataFlavor.imageFlavor) picture else throw UnsupportedFlavorException(f)
	}, null)

	fun pastedText(): String? = pasted(DataFlavor.stringFlavor) as? String

	/** Whether Ctrl+V means a picture. Programs such as Word offer words and a picture of them; then the words count. */
	fun hasOnlyPicture(): Boolean = pastedText().isNullOrEmpty() && (kinds().any { it == DataFlavor.imageFlavor || it.primaryType == "image" } || copiedPicture() != null || inWindows)

	/** The picture on the clipboard: straight from X11, as Java reads it, a copied picture file, or from Windows. */
	fun pastedPicture(): BufferedImage? =
		(if (kinds().any { it.primaryType == "image" }) X11Clipboard.read(RAW)?.let(Pictures::decode)?.let(::drawn) ?: (pasted(DataFlavor.imageFlavor) as? Image)?.let(::drawn) else null)
			?: copiedPicture()?.let { try { Pictures.load(it) } catch (_: Exception) { null } }
			?: if (inWindows) fromWindows() else null

	private val RAW = listOf("image/png", "image/bmp", "image/x-bmp", "image/x-MS-bmp", "image/jpeg", "image/gif")

	private fun kinds(): List<DataFlavor> = try { clipboard.availableDataFlavors.toList() } catch (_: IllegalStateException) { emptyList() }

	private fun copiedPicture(): File? = (pasted(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>()?.firstOrNull { f -> f.isFile && PICTURES.any(f.name.lowercase()::endsWith) }

	private val powershell = File("/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe")
	/** Running inside Windows, whose clipboard passes on words but not every picture. */
	private val inWindows by lazy { System.getenv("WSL_DISTRO_NAME") != null && powershell.exists() }

	/** Asks Windows itself for the picture on its clipboard. */
	private fun fromWindows(): BufferedImage? = try {
		val ask = "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; \$i=[Windows.Forms.Clipboard]::GetImage(); " +
			"if(\$i){\$m=New-Object IO.MemoryStream; \$i.Save(\$m,[Drawing.Imaging.ImageFormat]::Png); [Console]::Out.Write([Convert]::ToBase64String(\$m.ToArray()))}"
		val p = ProcessBuilder(powershell.path, "-NoProfile", "-STA", "-Command", ask).redirectError(ProcessBuilder.Redirect.DISCARD).start()
		p.outputStream.close()
		val stop = Thread { try { if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly() } catch (_: InterruptedException) { } }.apply { isDaemon = true; start() }
		val out = p.inputStream.use { it.readBytes() }
		stop.interrupt()
		Pictures.decode(Base64.getMimeDecoder().decode(out))
	} catch (_: Exception) { null }

	/** [im] in memory. Some programs leave the see-through part of every pixel at 0, which would show nothing. */
	private fun drawn(im: Image): BufferedImage? {
		if (im is BufferedImage) {
			if (!im.colorModel.hasAlpha()) return im
			val px = im.getRGB(0, 0, im.width, im.height, null, 0, im.width)
			if (px.any { it ushr 24 != 0 }) return im
			return BufferedImage(im.width, im.height, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, width, height, px, 0, width) }
		}
		val w = im.getWidth(null)
		val h = im.getHeight(null)
		if (w <= 0 || h <= 0) return null
		return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply { createGraphics().run { drawImage(im, 0, 0, null); dispose() } }
	}

	private fun pasted(f: DataFlavor): Any? = try {
		if (clipboard.isDataFlavorAvailable(f)) clipboard.getData(f) else null
	} catch (_: IOException) { null } catch (_: UnsupportedFlavorException) { null } catch (_: IllegalStateException) { null }
}
