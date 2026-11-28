package com.uyatame.ucrt.iso

/**
 * 既存セッションのツリーと、新しく追加するファイルのツリーを合成する。
 *
 * 方針:
 * - 同名のファイルは新しいもので置き換える(古いデータは盤上に残るが参照しない)
 * - 同名のディレクトリ同士は中身を再帰的に合成する
 * - 追加ツリーに無い古い項目はそのまま残す
 * - ディレクトリは書き込み時に全て作り直すので、古いディレクトリの extent は使わない
 */
object SessionMerger {
    fun merge(existing: IsoDir?, added: IsoDir): IsoDir {
        if (existing == null) return added
        mergeInto(existing, added)
        return existing
    }

    private fun mergeInto(target: IsoDir, added: IsoDir) {
        for (node in added.sortedChildren()) {
            val old = target.children.firstOrNull { it.name.equals(node.name, ignoreCase = true) }
            when (node) {
                is IsoDir -> {
                    if (old is IsoDir) {
                        mergeInto(old, node)
                    } else {
                        target.children.removeAll { it.name.equals(node.name, ignoreCase = true) }
                        target.add(node)
                    }
                }
                is IsoFile -> {
                    target.children.removeAll { it.name.equals(node.name, ignoreCase = true) }
                    target.add(node)
                }
            }
        }
    }
}