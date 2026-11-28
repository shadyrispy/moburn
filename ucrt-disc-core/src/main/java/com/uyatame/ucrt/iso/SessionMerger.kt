package com.uyatame.ucrt.iso

/**
 * 将既有会话的树与新添加文件的树合并。
 *
 * 方针:
 * - 同名文件用新的替换（旧数据留在盘上但不引用）
 * - 同名目录之间递归合并内容
 * - 添加树中没有的旧条目原样保留
 * - 目录在写入时全部重建，因此不使用旧目录的 extent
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