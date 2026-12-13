package com.akashic.shell

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/** Read public tree fields without simulating Android callbacks, timing or gestures. */
private class ReplayNode(val id: Int, val parent: Int, private val attr: JsonObject) : TraceNode {
    fun value(key: String) = attr.get(key)?.takeUnless { it.isJsonNull }?.asString
    val children = mutableListOf<ReplayNode>()
    val text get() = value("text")
    val description get() = value("desc")
    val resource get() = value("id")
    val index get() = attr["index"].asInt
    val clickable get() = attr["clickable"].asBoolean
    override val visible get() = attr.get("visibleToUser")?.asBoolean ?: true
    override val allowed get() = value("password") != "true"
    override val childCount get() = children.size
    override fun child(index: Int) = children[index]

    override fun fields(): Map<String, Any> {
        val row = mutableMapOf<String, Any>("index" to id)
        if (value("editable") != "true") {
            TraceText.put(row, "text", text)
            TraceText.put(row, "desc", description)
        }
        return row
    }
}

/** Validate parent links and restore sibling order before comparing with the raw snapshot. */
private fun tree(json: JsonObject): List<ReplayNode> {
    // 1. A flat export must have unique IDs and exactly one root.
    val nodes = json["nodes"].asJsonArray.map {
        val n = it.asJsonObject
        ReplayNode(n["id"].asInt, n["pid"].asInt, n["attr"].asJsonObject)
    }
    val byId = nodes.associateBy { it.id }
    require(byId.size == nodes.size && -1 !in byId)
    val root = nodes.single { it.parent == -1 }
    for (n in nodes) if (n !== root) byId.getValue(n.parent).children.add(n)

    // 2. Every node must be reachable. A disconnected cycle would distort the denominator.
    val ordered = mutableListOf(root)
    var i = 0
    while (i < ordered.size) {
        val n = ordered[i++]
        n.children.sortBy { it.index }
        ordered.addAll(n.children)
    }
    require(ordered.size == nodes.size)
    return ordered
}

/** Measure preservation against all visible nodes, including unlabelled and ID-less sources. */
fun main(args: Array<String>) {
    val base = File(args.single())
    val files = listOf(base, base.resolve("newer")).filter { it.exists() }.flatMap {
        requireNotNull(it.listFiles()).filter { f -> f.name.matches(Regex("[0-9]+[.]json")) }
    }.sorted()
    require(files.isNotEmpty())
    for (file in files) {
        require(file.length() in 1..1_000_000)
        val json = file.reader().use { JsonParser.parseReader(it).asJsonObject }
        val nodes = tree(json)
        val page = TracePage.read(nodes.first()) { false }
        val kept = page.nodes.associateBy { it["index"] }
        val visible = nodes.filter { it.visible }
        val named = visible.filter { !it.text.isNullOrBlank() || !it.description.isNullOrBlank() }
        val preserved = named.filter { n ->
            val row = kept[n.id]
            row != null && (n.text.isNullOrEmpty() || n.text == row["text"]) &&
                (n.description.isNullOrEmpty() || n.description == row["desc"])
        }
        val noId = named.filter { it.resource == null }
        val controls = visible.filter { it.clickable }
        println("${file.nameWithoutExtension} total=${nodes.size} visible=${visible.size} kept=${kept.size} " +
            "named=${named.size} verbatim=${preserved.size} noId=${noId.size} noIdKept=${noId.count { it in preserved }} " +
            "clickable=${controls.size} controlsKept=${controls.count { it.id in kept }} " +
            "editable=${named.count { it.value("editable") == "true" }} " +
            "redacted=${page.nodes.count { it["redacted"] == true }} partial=${if (page.omissions.isEmpty()) 0 else 1}")
    }
}
