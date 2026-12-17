package com.honeybadger.lightningwatch

/**
 * Decides once, for every town, the zoom from which its name fits without
 * touching a more important one. Names then never jump or flicker while the
 * map moves, and drawing them needs no layout work.
 */
object MapLabels {
    class Town(val name: String, val lat: Double, val lon: Double, val rank: Int, val people: Int)
    class Label(val name: String, val x: Double, val y: Double, val fromZoom: Float)

    /** [worldAt0] is the world's width at zoom 0, in the same unit as [width] and [height]. */
    fun place(towns: List<Town>, worldAt0: Double, height: Float, width: (String) -> Float): List<Label> {
        class Waiting(val t: Town, val x: Double, val y: Double, val w: Float)
        val waiting = towns.sortedWith(compareBy({ it.rank }, { -it.people }))
            .map { Waiting(it, Mercator.x(it.lon), Mercator.y(it.lat), width(it.name)) }.toMutableList()
        val done = ArrayList<Label>()
        val boxes = ArrayList<Waiting>()
        var zoom = MIN_ZOOM
        while (zoom <= MAX_ZOOM) {
            val world = worldAt0 * Math.pow(2.0, zoom.toDouble())
            // Coarse grid, so each name is only compared with its neighbours.
            val cell = 2.0 * (boxes + waiting).maxOf { it.w.toDouble() }
            val grid = HashMap<Long, MutableList<Waiting>>()
            fun key(x: Double, y: Double) = (Math.floor(x * world / cell).toLong() shl 32) + Math.floor(y * world / cell).toLong()
            for (b in boxes) grid.getOrPut(key(b.x, b.y)) { ArrayList() } += b
            val it = waiting.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (c.t.rank > zoom) continue
                val free = (-1..1).all { i ->
                    (-1..1).all { j ->
                        grid[key(c.x + i * cell / world, c.y + j * cell / world)].orEmpty().none { o ->
                            val dx = (c.x - o.x) * world
                            val dy = (c.y - o.y) * world
                            dx < o.w && -dx < c.w && Math.abs(dy) < height
                        }
                    }
                }
                if (!free) continue
                it.remove()
                boxes += c
                grid.getOrPut(key(c.x, c.y)) { ArrayList() } += c
                done += Label(c.t.name, c.x, c.y, zoom)
            }
            zoom += 0.5f
        }
        return done
    }

    const val MIN_ZOOM = 3f
    const val MAX_ZOOM = 12f
}
