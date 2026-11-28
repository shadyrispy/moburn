package com.uyatame.moburn

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** データ光盘アプリで使う最小限のアイコン */
object AppIcons {
    private fun icon(name: String, path: String, evenOdd: Boolean = false): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = addPathNodes(path),
                pathFillType = if (evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
                fill = SolidColor(Color.Black),
            )
            .build()

    val Disc = icon(
        "Disc",
        "M12,2a10,10 0 1,0 0.001,0zM12,7a5,5 0 1,1 -0.001,0zM12,10.5a1.5,1.5 0 1,0 0.001,0z",
        evenOdd = true,
    )
    val File = icon("File", "M6.5,3.8h7l4,4v12.4h-11V3.8zM13.5,3.8v4h4")
    val Folder = icon("Folder", "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z")
    val Eject = icon("Eject", "M12,4L20,13H4Z M4,15H20V19H4Z")
}
