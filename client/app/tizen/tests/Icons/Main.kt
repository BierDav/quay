import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp

fun main() {
    for ((name, icon) in allIcons) {
        val paths = icon.root.filterIsInstance<VectorPath>()
        check(paths.isNotEmpty() && paths.all { it.pathData.isNotEmpty() }) { "$name is empty" }
        check(icon.defaultWidth == 24.dp && icon.viewportWidth == 24f) { "$name is ${icon.defaultWidth} wide" }
        check(icon.autoMirror == name.startsWith("automirrored.")) { "$name: autoMirror is ${icon.autoMirror}" }
        val own = icon.name.lowercase().replace(".", "")
        check(own == name.lowercase().replace(".", "")) { "$name is called ${icon.name}" }
    }
    println("${allIcons.size} icons")
}
