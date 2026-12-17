package com.honeybadger.lightningwatch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Minimal read-only HDF5 reader for GOES GLM L2 LCFA files, just enough to
 * pull the flash_lat / flash_lon / flash_quality_flag arrays out of a file
 * on S3 with HTTP range requests instead of downloading the whole ~300 KB.
 *
 * Supports what those netCDF-4 files use: superblock v2/v3, object headers
 * v1 and v2 (with continuation blocks), dense link storage (fractal heap +
 * v2 B-tree name index) and compact link messages, chunked layout v3 with a
 * v1 B-tree chunk index, and shuffle + deflate filters. Anything else throws
 * {@link IOException}.
 *
 * The three datasets are walked in lockstep and each step's reads are
 * handed to {@link Source#readMany} together, so an HTTP source can issue
 * them in parallel: about ten round trips per file.
 *
 * Pure Java (no Android APIs) so it can be tested on a desktop JVM.
 */
public final class GlmReader {

    /** Random-access byte source, e.g. an HTTP range fetcher. */
    public interface Source {
        /** Returns up to {@code len} bytes at {@code offset} (fewer only at end of file). */
        byte[] read(long offset, int len) throws IOException;

        /** Several reads at once; override to run them concurrently. */
        default byte[][] readMany(long[] offsets, int[] lens) throws IOException {
            byte[][] out = new byte[offsets.length][];
            for (int i = 0; i < offsets.length; i++) out[i] = read(offsets[i], lens[i]);
            return out;
        }
    }

    /** Flash arrays from one file; quality 0 = good. */
    public static final class Flashes {
        public final float[] lat;
        public final float[] lon;
        public final short[] quality;

        Flashes(float[] lat, float[] lon, short[] quality) {
            this.lat = lat;
            this.lon = lon;
            this.quality = quality;
        }
    }

    /**
     * Remembers which byte ranges recent files had in common. NOAA writes
     * every file with the same software, so nearly all the metadata sits at
     * the same offsets each time; fetching those ranges up front cuts a read
     * from nine round trips to about three. A wrong guess only wastes a few
     * KB, because ranges are just cached bytes that the reader still parses.
     */
    public static final class Layout {
        private static final int MERGE_GAP = 2048;
        /** Metadata ends about here; beyond it offsets vary and could be past the end of a small file. */
        private static final long LIMIT = 150_000;
        private TreeMap<Long, Long> previous;
        private TreeMap<Long, Long> stable = new TreeMap<>();

        /** Ranges to fetch first, as {offset, length}; empty until two files have been read. */
        synchronized List<long[]> guess() {
            List<long[]> out = new ArrayList<>();
            for (Map.Entry<Long, Long> e : stable.entrySet()) {
                if (e.getValue() > LIMIT) continue;
                long[] last = out.isEmpty() ? null : out.get(out.size() - 1);
                if (last != null && e.getKey() - (last[0] + last[1]) <= MERGE_GAP) {
                    last[1] = Math.max(last[1], e.getValue() - last[0]);
                } else {
                    out.add(new long[]{e.getKey(), e.getValue() - e.getKey()});
                }
            }
            return out;
        }

        /** True once {@link #guess} has something to offer. */
        public synchronized boolean known() {
            return !stable.isEmpty();
        }

        synchronized void learn(TreeMap<Long, Long> reads) {
            // Merge overlapping reads first.
            TreeMap<Long, Long> touched = new TreeMap<>();
            for (Map.Entry<Long, Long> e : reads.entrySet()) {
                Map.Entry<Long, Long> last = touched.lastEntry();
                if (last != null && e.getKey() <= last.getValue()) {
                    touched.put(last.getKey(), Math.max(last.getValue(), e.getValue()));
                } else {
                    touched.put(e.getKey(), e.getValue());
                }
            }
            if (previous != null) {
                TreeMap<Long, Long> both = new TreeMap<>();
                for (Map.Entry<Long, Long> e : touched.entrySet()) {
                    for (Map.Entry<Long, Long> p : previous.entrySet()) {
                        long a = Math.max(e.getKey(), p.getKey());
                        long b = Math.min(e.getValue(), p.getValue());
                        if (a < b) both.put(a, b);
                    }
                }
                stable = both;
            }
            previous = touched;
        }

        /** Drop the guesses, e.g. after a read that used them failed. */
        public synchronized void forget() {
            previous = null;
            stable = new TreeMap<>();
        }
    }

    /**
     * Caches fetched ranges and rounds small reads up to {@code minFetch}
     * bytes, so walking one structure costs one request, not dozens.
     */
    public static final class CachingSource implements Source {
        private final Source inner;
        private final int minFetch;
        private final TreeMap<Long, byte[]> cache = new TreeMap<>();
        private final TreeMap<Long, Long> touched = new TreeMap<>();
        private final Layout layout;
        public int requests = 0;
        public int roundTrips = 0;
        public long bytesFetched = 0;

        public CachingSource(Source inner, int minFetch) {
            this(inner, minFetch, null);
        }

        public CachingSource(Source inner, int minFetch, Layout layout) {
            this.inner = inner;
            this.minFetch = minFetch;
            this.layout = layout;
        }

        /** Fetch what recent files had in common, in one batch. Call before parsing. */
        public void warmUp() throws IOException {
            List<long[]> guess = layout.guess();
            if (guess.isEmpty()) return;
            long[] o = new long[guess.size()];
            int[] l = new int[guess.size()];
            for (int i = 0; i < o.length; i++) {
                o[i] = guess.get(i)[0];
                l[i] = (int) guess.get(i)[1];
            }
            prefetch(o, l);
            touched.clear();
        }

        /** Call after a file parsed cleanly, so the next one can be read faster. */
        public void learn() {
            layout.learn(touched);
        }

        private byte[] cached(long offset, int len) {
            // A few entries back is enough: cached ranges rarely nest deeply.
            Map.Entry<Long, byte[]> e = cache.floorEntry(offset);
            for (int i = 0; e != null && i < 8; i++) {
                if (offset + len <= e.getKey() + e.getValue().length) {
                    byte[] out = new byte[len];
                    System.arraycopy(e.getValue(), (int) (offset - e.getKey()), out, 0, len);
                    return out;
                }
                e = cache.lowerEntry(e.getKey());
            }
            return null;
        }

        @Override
        public byte[] read(long offset, int len) throws IOException {
            touched.merge(offset, offset + len, Math::max);
            byte[] hit = cached(offset, len);
            if (hit != null) return hit;
            prefetch(new long[]{offset}, new int[]{len});
            hit = cached(offset, len);
            if (hit != null) return hit;
            // Fetch ran into end of file: hand back what exists.
            byte[] e = cache.get(offset);
            if (e == null) throw new IOException("short read at " + offset);
            return e.length <= len ? e : java.util.Arrays.copyOf(e, len);
        }

        @Override
        public byte[][] readMany(long[] offsets, int[] lens) throws IOException {
            prefetch(offsets, lens);
            byte[][] out = new byte[offsets.length][];
            for (int i = 0; i < offsets.length; i++) out[i] = read(offsets[i], lens[i]);
            return out;
        }

        /** Fetches every range not already cached, in one batch. */
        public void prefetch(long[] offsets, int[] lens) throws IOException {
            for (int i = 0; i < offsets.length; i++) touched.merge(offsets[i], offsets[i] + lens[i], Math::max);
            List<Long> offs = new ArrayList<>();
            List<Integer> ls = new ArrayList<>();
            for (int i = 0; i < offsets.length; i++) {
                if (cached(offsets[i], lens[i]) != null) continue;
                if (offs.contains(offsets[i])) continue;
                offs.add(offsets[i]);
                ls.add(Math.max(lens[i], minFetch));
            }
            if (offs.isEmpty()) return;
            long[] o = new long[offs.size()];
            int[] l = new int[offs.size()];
            for (int i = 0; i < o.length; i++) {
                o[i] = offs.get(i);
                l[i] = ls.get(i);
            }
            byte[][] got = o.length == 1 ? new byte[][]{inner.read(o[0], l[0])} : inner.readMany(o, l);
            roundTrips++;
            for (int i = 0; i < o.length; i++) {
                requests++;
                bytesFetched += got[i].length;
                cache.put(o[i], got[i]);
            }
        }
    }

    private static final String[] NAMES = {"flash_lat", "flash_lon", "flash_quality_flag"};
    private static final int[] ELEM = {4, 4, 2};
    private static final int HEADER_GUESS = 1024;

    private final Source src;

    public GlmReader(Source src) {
        this.src = src;
    }

    public Flashes readFlashes() throws IOException {
        long root = readSuperblock();
        Map<String, Long> links = findLinks(root);
        int n = NAMES.length;

        // Step 1: dataset object headers (plus any continuation blocks).
        long[] addrs = new long[n];
        for (int i = 0; i < n; i++) addrs[i] = links.get(NAMES[i]);
        src.readMany(addrs, fill(n, HEADER_GUESS));
        List<long[]> conts = new ArrayList<>();
        for (long a : addrs) conts.addAll(continuations(a));
        if (!conts.isEmpty()) prefetchRanges(conts);
        DatasetInfo[] info = new DatasetInfo[n];
        for (int i = 0; i < n; i++) info[i] = datasetInfo(addrs[i], ELEM[i]);

        // Step 2: chunk index nodes, level by level, across all datasets.
        List<List<long[]>> chunks = new ArrayList<>();
        List<Long> nodes = new ArrayList<>();
        List<Integer> owner = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            chunks.add(new ArrayList<>());
            if (info[i].n > 0 && info[i].btree != -1L) {
                nodes.add(info[i].btree);
                owner.add(i);
            }
        }
        while (!nodes.isEmpty()) {
            long[] na = new long[nodes.size()];
            for (int k = 0; k < na.length; k++) na[k] = nodes.get(k);
            byte[][] heads = src.readMany(na, fill(na.length, HEADER_GUESS));
            List<Long> next = new ArrayList<>();
            List<Integer> nextOwner = new ArrayList<>();
            for (int k = 0; k < na.length; k++) {
                ByteBuffer h = ByteBuffer.wrap(heads[k]).order(ByteOrder.LITTLE_ENDIAN);
                expect(h, "TREE");
                int level = h.get(5) & 0xff;
                int used = h.getShort(6) & 0xffff;
                ByteBuffer b = buf(na[k] + 24, used * (24 + 8) + 24);
                for (int e = 0; e < used; e++) {
                    int size = b.getInt();
                    int mask = b.getInt();
                    long start = b.getLong();
                    b.getLong();
                    long child = b.getLong();
                    if (level > 0) {
                        next.add(child);
                        nextOwner.add(owner.get(k));
                    } else {
                        chunks.get(owner.get(k)).add(new long[]{child, size, mask, start});
                    }
                }
            }
            nodes = next;
            owner = nextOwner;
        }

        // Step 3: all chunk payloads in one batch.
        List<long[]> payloads = new ArrayList<>();
        for (List<long[]> c : chunks) for (long[] ch : c) payloads.add(new long[]{ch[0], ch[1]});
        if (!payloads.isEmpty()) prefetchRanges(payloads);

        byte[][] data = new byte[n][];
        for (int i = 0; i < n; i++) {
            DatasetInfo d = info[i];
            data[i] = new byte[(int) d.n * d.elemSize];
            for (long[] ch : chunks.get(i)) {
                byte[] raw = src.read(ch[0], (int) ch[1]);
                byte[] un = unfilter(raw, d.filters, (int) ch[2], d.chunkElems * d.elemSize, d.elemSize);
                int dst = (int) ch[3] * d.elemSize;
                int len = Math.min(un.length, data[i].length - dst);
                if (len > 0) System.arraycopy(un, 0, data[i], dst, len);
            }
        }
        float[] lat = toFloats(data[0]);
        float[] lon = toFloats(data[1]);
        short[] q = toShorts(data[2]);
        if (lat.length != lon.length || lat.length != q.length) {
            throw new IOException("flash array lengths differ");
        }
        return new Flashes(lat, lon, q);
    }

    private void prefetchRanges(List<long[]> ranges) throws IOException {
        long[] o = new long[ranges.size()];
        int[] l = new int[ranges.size()];
        for (int i = 0; i < o.length; i++) {
            o[i] = ranges.get(i)[0];
            l[i] = (int) ranges.get(i)[1];
        }
        src.readMany(o, l);
    }

    // ---- superblock ----

    private long readSuperblock() throws IOException {
        ByteBuffer b = buf(0, 48);
        if (b.get(0) != (byte) 0x89 || b.get(1) != 'H' || b.get(2) != 'D' || b.get(3) != 'F') {
            throw new IOException("not HDF5");
        }
        b.position(8);
        int ver = u8(b);
        if (ver != 2 && ver != 3) throw new IOException("superblock v" + ver + " unsupported");
        if (u8(b) != 8 || u8(b) != 8) throw new IOException("non-8-byte offsets");
        u8(b); // flags
        if (b.getLong() != 0) throw new IOException("nonzero base address");
        b.getLong(); // superblock extension
        b.getLong(); // EOF
        return b.getLong(); // root group object header
    }

    // ---- object headers ----

    private static final class Msg {
        final int type;
        final ByteBuffer body;

        Msg(int type, ByteBuffer body) {
            this.type = type;
            this.body = body;
        }
    }

    /** Continuation blocks named in the primary header chunk: {addr, len}. */
    private List<long[]> continuations(long addr) throws IOException {
        List<long[]> out = new ArrayList<>();
        List<Msg> msgs = new ArrayList<>();
        readObjectHeader(addr, msgs, false);
        for (Msg m : msgs) {
            if (m.type == 0x10) out.add(new long[]{m.body.getLong(0), m.body.getLong(8)});
        }
        return out;
    }

    private List<Msg> readObjectHeader(long addr) throws IOException {
        List<Msg> out = new ArrayList<>();
        readObjectHeader(addr, out, true);
        return out;
    }

    private void readObjectHeader(long addr, List<Msg> out, boolean follow) throws IOException {
        ByteBuffer b = buf(addr, 16);
        if (b.get(0) == 'O' && b.get(1) == 'H' && b.get(2) == 'D' && b.get(3) == 'R') {
            b.position(4);
            int ver = u8(b);
            if (ver != 2) throw new IOException("OHDR v" + ver);
            int flags = u8(b);
            int skip = ((flags & 0x20) != 0 ? 16 : 0) + ((flags & 0x10) != 0 ? 4 : 0);
            int sizeLen = 1 << (flags & 3);
            long chunkSize = uint(buf(addr + 6 + skip, sizeLen), sizeLen);
            walkV2(addr + 6 + skip + sizeLen, chunkSize, flags, out, follow);
        } else {
            int ver = b.get(0) & 0xff;
            if (ver != 1) throw new IOException("object header version " + ver);
            int nmsgs = b.getShort(2) & 0xffff;
            long size = b.getInt(8) & 0xffffffffL;
            walkV1(addr + 16, size, out, new int[]{nmsgs}, follow);
        }
    }

    private void walkV2(long start, long len, int flags, List<Msg> out, boolean follow) throws IOException {
        ByteBuffer b = buf(start, (int) len);
        boolean order = (flags & 0x04) != 0;
        int hdr = order ? 6 : 4;
        while (b.remaining() >= hdr) {
            int type = u8(b);
            int size = b.getShort() & 0xffff;
            u8(b); // msg flags
            if (order) b.getShort();
            if (size > b.remaining()) break;
            ByteBuffer body = slice(b, size);
            if (type == 0x10 && follow) {
                long a = body.getLong();
                long l = body.getLong();
                ByteBuffer c = buf(a, 4);
                expect(c, "OCHK");
                walkV2(a + 4, l - 8, flags, out, true); // minus signature and checksum
            } else if (type != 0) {
                out.add(new Msg(type, body));
            }
        }
    }

    private void walkV1(long start, long len, List<Msg> out, int[] left, boolean follow) throws IOException {
        ByteBuffer b = buf(start, (int) len);
        while (b.remaining() >= 8 && left[0] > 0) {
            int type = b.getShort() & 0xffff;
            int size = b.getShort() & 0xffff;
            b.getInt(); // flags + reserved
            if (size > b.remaining()) break;
            ByteBuffer body = slice(b, size);
            left[0]--;
            if (type == 0x10 && follow) {
                walkV1(body.getLong(), body.getLong(), out, left, true);
            } else if (type != 0) {
                out.add(new Msg(type, body));
            }
        }
    }

    // ---- links ----

    private Map<String, Long> findLinks(long groupAddr) throws IOException {
        Map<String, Long> found = new HashMap<>();
        long heapAddr = -1L, nameIndex = -1L;
        for (Msg m : readObjectHeader(groupAddr)) {
            if (m.type == 0x06) {
                parseLink(m.body, found);
            } else if (m.type == 0x02) {
                ByteBuffer b = m.body;
                u8(b); // version
                int flags = u8(b);
                if ((flags & 1) != 0) b.getLong();
                heapAddr = b.getLong();
                nameIndex = b.getLong();
            }
        }
        if (found.size() < NAMES.length && heapAddr != -1L && nameIndex != -1L) {
            // Fetch the heap and B-tree headers together.
            src.readMany(new long[]{heapAddr, nameIndex}, new int[]{160, 38});
            Heap heap = new Heap(heapAddr);
            // Name-index records are {lookup3 hash, heap ID}; only fetch
            // heap objects whose hash matches a wanted name.
            Map<Integer, String> hashes = new HashMap<>();
            for (String s : NAMES) hashes.put(lookup3(s.getBytes(StandardCharsets.UTF_8)), s);
            List<byte[]> ids = new ArrayList<>();
            for (byte[] rec : btree2Records(nameIndex)) {
                int h = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
                if (hashes.containsKey(h)) {
                    byte[] id = new byte[rec.length - 4];
                    System.arraycopy(rec, 4, id, 0, id.length);
                    ids.add(id);
                }
            }
            heap.prefetch(ids);
            for (byte[] id : ids) parseLink(heap.get(id), found);
        }
        for (String s : NAMES) if (!found.containsKey(s)) throw new IOException("missing " + s);
        return found;
    }

    private static void parseLink(ByteBuffer b, Map<String, Long> found) throws IOException {
        int ver = u8(b);
        if (ver != 1) throw new IOException("link msg v" + ver);
        int flags = u8(b);
        int linkType = 0;
        if ((flags & 0x08) != 0) linkType = u8(b);
        if ((flags & 0x04) != 0) b.getLong();
        if ((flags & 0x10) != 0) u8(b);
        int nameLen = (int) uint(b, 1 << (flags & 3));
        byte[] nm = new byte[nameLen];
        b.get(nm);
        String name = new String(nm, StandardCharsets.UTF_8);
        if (linkType != 0) return;
        for (String s : NAMES) if (s.equals(name)) found.put(name, b.getLong());
    }

    /** Fractal heap with managed objects only (all a netCDF link index needs). */
    private final class Heap {
        final int heapIdLen, tableWidth, maxHeapBits, curRows, offBytes, lenBytes;
        final long startBlock, maxDirect, rootAddr;
        long[] blockAddr, blockOff, blockSize;

        Heap(long addr) throws IOException {
            ByteBuffer b = buf(addr, 160);
            expect(b, "FRHP");
            b.position(5);
            heapIdLen = b.getShort() & 0xffff;
            if ((b.getShort() & 0xffff) != 0) throw new IOException("filtered heap");
            u8(b); // flags
            b.getInt(); // max managed object size
            b.position(b.position() + 12 * 8); // twelve offset/length fields
            tableWidth = b.getShort() & 0xffff;
            startBlock = b.getLong();
            maxDirect = b.getLong();
            maxHeapBits = b.getShort() & 0xffff;
            b.getShort(); // starting rows
            rootAddr = b.getLong();
            curRows = b.getShort() & 0xffff;
            offBytes = (maxHeapBits + 7) / 8;
            int maxDirectBits = 64 - Long.numberOfLeadingZeros(maxDirect);
            lenBytes = Math.min((maxDirectBits + 7) / 8, heapIdLen - 1 - offBytes);
        }

        private void loadBlocks() throws IOException {
            if (blockAddr != null) return;
            if (curRows == 0) {
                blockAddr = new long[]{rootAddr};
                blockOff = new long[]{0};
                blockSize = new long[]{startBlock};
                return;
            }
            int nb = curRows * tableWidth;
            ByteBuffer b = buf(rootAddr, 5 + 8 + offBytes + nb * 8);
            expect(b, "FHIB");
            b.position(5 + 8 + offBytes);
            blockAddr = new long[nb];
            blockOff = new long[nb];
            blockSize = new long[nb];
            long off = 0;
            for (int r = 0, k = 0; r < curRows; r++) {
                long size = r < 2 ? startBlock : startBlock << (r - 1);
                if (size > maxDirect) throw new IOException("nested indirect heap blocks");
                for (int c = 0; c < tableWidth; c++, k++) {
                    blockAddr[k] = b.getLong();
                    blockOff[k] = off;
                    blockSize[k] = size;
                    off += size;
                }
            }
        }

        /** {offset in heap, length} of a managed-object heap ID. */
        private long[] decode(byte[] id) throws IOException {
            if (((id[0] >> 4) & 3) != 0) throw new IOException("non-managed heap object");
            ByteBuffer b = ByteBuffer.wrap(id).order(ByteOrder.LITTLE_ENDIAN);
            b.position(1);
            long off = uint(b, offBytes);
            long len = uint(b, lenBytes);
            return new long[]{off, len};
        }

        private int blockOf(long off) throws IOException {
            loadBlocks();
            for (int k = 0; k < blockAddr.length; k++) {
                if (off >= blockOff[k] && off < blockOff[k] + blockSize[k]) {
                    if (blockAddr[k] == -1L) throw new IOException("unallocated heap block");
                    return k;
                }
            }
            throw new IOException("heap offset out of range");
        }

        /** Fetch the whole direct blocks holding these objects, in one batch. */
        void prefetch(List<byte[]> ids) throws IOException {
            List<long[]> r = new ArrayList<>();
            for (byte[] id : ids) {
                int k = blockOf(decode(id)[0]);
                r.add(new long[]{blockAddr[k], blockSize[k]});
            }
            if (!r.isEmpty()) prefetchRanges(r);
        }

        ByteBuffer get(byte[] id) throws IOException {
            long[] ol = decode(id);
            int k = blockOf(ol[0]);
            return buf(blockAddr[k] + (ol[0] - blockOff[k]), (int) ol[1]);
        }
    }

    /** All records of a v2 B-tree (any depth), as raw bytes. */
    private List<byte[]> btree2Records(long hdrAddr) throws IOException {
        ByteBuffer b = buf(hdrAddr, 38);
        expect(b, "BTHD");
        b.position(6);
        int nodeSize = b.getInt();
        int recSize = b.getShort() & 0xffff;
        int depth = b.getShort() & 0xffff;
        b.position(b.position() + 2);
        long root = b.getLong();
        int nRoot = b.getShort() & 0xffff;
        long total = b.getLong();
        // Widths of the child record-count fields (bytes to encode the max).
        long[] maxRecs = new long[depth + 1];
        long[] cumMax = new long[depth + 1];
        maxRecs[0] = (nodeSize - 10) / recSize;
        cumMax[0] = maxRecs[0];
        for (int d = 1; d <= depth; d++) {
            int ptrSize = 8 + bytesFor(maxRecs[d - 1]) + (d > 1 ? bytesFor(cumMax[d - 1]) : 0);
            maxRecs[d] = (nodeSize - 10 - ptrSize) / (recSize + ptrSize);
            cumMax[d] = (maxRecs[d] + 1) * cumMax[d - 1] + maxRecs[d];
        }
        List<byte[]> out = new ArrayList<>();
        // Breadth-first so each level's nodes are fetched in one batch.
        List<long[]> level = new ArrayList<>();
        level.add(new long[]{root, nRoot});
        for (int d = depth; d >= 0; d--) {
            long[] o = new long[level.size()];
            for (int i = 0; i < o.length; i++) o[i] = level.get(i)[0];
            byte[][] nodes = src.readMany(o, fill(o.length, nodeSize));
            List<long[]> next = new ArrayList<>();
            for (int i = 0; i < o.length; i++) {
                ByteBuffer nb = ByteBuffer.wrap(nodes[i]).order(ByteOrder.LITTLE_ENDIAN);
                expect(nb, d == 0 ? "BTLF" : "BTIN");
                nb.position(6);
                int n = (int) level.get(i)[1];
                for (int r = 0; r < n; r++) {
                    byte[] rec = new byte[recSize];
                    nb.get(rec);
                    out.add(rec);
                }
                if (d > 0) {
                    int cb = bytesFor(maxRecs[d - 1]);
                    int tb = d > 1 ? bytesFor(cumMax[d - 1]) : 0;
                    for (int c = 0; c <= n; c++) {
                        long child = nb.getLong();
                        long cn = uint(nb, cb);
                        if (tb > 0) uint(nb, tb);
                        next.add(new long[]{child, cn});
                    }
                }
            }
            level = next;
        }
        if (out.size() != total) throw new IOException("btree record count mismatch");
        return out;
    }

    // ---- datasets ----

    private static final class DatasetInfo {
        long n = -1;
        int elemSize;
        long btree = -1;
        int chunkElems = -1;
        final List<Integer> filters = new ArrayList<>();
    }

    private DatasetInfo datasetInfo(long addr, int elemSize) throws IOException {
        DatasetInfo d = new DatasetInfo();
        d.elemSize = elemSize;
        int typeSize = -1;
        boolean bigEndian = false;
        for (Msg m : readObjectHeader(addr)) {
            ByteBuffer b = m.body;
            switch (m.type) {
                case 0x01: { // dataspace
                    int ver = u8(b);
                    int rank = u8(b);
                    u8(b); // flags
                    if (ver == 1) b.position(b.position() + 5);
                    else u8(b); // type
                    if (rank != 1) throw new IOException("rank " + rank);
                    d.n = b.getLong();
                    break;
                }
                case 0x03: { // datatype
                    int cls = u8(b) & 0x0f;
                    int bits0 = u8(b);
                    b.getShort();
                    typeSize = b.getInt();
                    if (cls != 0 && cls != 1) throw new IOException("datatype class " + cls);
                    bigEndian = (bits0 & 1) != 0;
                    break;
                }
                case 0x08: { // data layout
                    int ver = u8(b);
                    if (ver != 3) throw new IOException("layout v" + ver);
                    if (u8(b) != 2) throw new IOException("not chunked");
                    if (u8(b) != 2) throw new IOException("chunk rank");
                    d.btree = b.getLong();
                    d.chunkElems = b.getInt();
                    break;
                }
                case 0x0B: { // filter pipeline
                    int ver = u8(b);
                    int nf = u8(b);
                    if (ver == 1) b.position(b.position() + 6);
                    for (int i = 0; i < nf; i++) {
                        int id = b.getShort() & 0xffff;
                        int nameLen = (ver == 1 || id >= 256) ? b.getShort() & 0xffff : 0;
                        b.getShort(); // flags
                        int nv = b.getShort() & 0xffff;
                        if (nameLen > 0) b.position(b.position() + (ver == 1 ? (nameLen + 7) / 8 * 8 : nameLen));
                        b.position(b.position() + nv * 4);
                        if (ver == 1 && nv % 2 == 1) b.position(b.position() + 4);
                        if (id != 1 && id != 2) throw new IOException("filter " + id);
                        d.filters.add(id);
                    }
                    break;
                }
                default:
                    break;
            }
        }
        if (d.n < 0 || typeSize != elemSize) throw new IOException("unexpected dataset");
        if (bigEndian) throw new IOException("big-endian data");
        if (d.n > 0 && d.btree == -1L) d.n = 0; // nothing written
        return d;
    }

    private static byte[] unfilter(byte[] raw, List<Integer> filters, int mask, int expected, int elemSize)
            throws IOException {
        byte[] d = raw;
        for (int i = filters.size() - 1; i >= 0; i--) {
            if ((mask & (1 << i)) != 0) continue;
            int id = filters.get(i);
            if (id == 1) d = inflate(d, expected);
            else if (id == 2) d = unshuffle(d, elemSize);
        }
        return d;
    }

    private static byte[] inflate(byte[] in, int expected) throws IOException {
        Inflater inf = new Inflater();
        try {
            inf.setInput(in);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(expected, 64));
            byte[] tmp = new byte[8192];
            while (!inf.finished()) {
                int k = inf.inflate(tmp);
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                bos.write(tmp, 0, k);
            }
            return bos.toByteArray();
        } catch (DataFormatException e) {
            throw new IOException("deflate: " + e.getMessage());
        } finally {
            inf.end();
        }
    }

    private static byte[] unshuffle(byte[] in, int elemSize) {
        int n = in.length / elemSize;
        byte[] out = new byte[in.length];
        for (int byteIdx = 0; byteIdx < elemSize; byteIdx++) {
            int base = byteIdx * n;
            for (int i = 0; i < n; i++) out[i * elemSize + byteIdx] = in[base + i];
        }
        System.arraycopy(in, n * elemSize, out, n * elemSize, in.length - n * elemSize);
        return out;
    }

    // ---- helpers ----

    /** Bob Jenkins' lookup3 hashlittle, as HDF5 uses for link-name hashes. */
    static int lookup3(byte[] k) {
        int length = k.length;
        int a, b, c;
        a = b = c = 0xdeadbeef + length;
        int o = 0;
        while (length > 12) {
            a += le32(k, o);
            b += le32(k, o + 4);
            c += le32(k, o + 8);
            a -= c; a ^= Integer.rotateLeft(c, 4); c += b;
            b -= a; b ^= Integer.rotateLeft(a, 6); a += c;
            c -= b; c ^= Integer.rotateLeft(b, 8); b += a;
            a -= c; a ^= Integer.rotateLeft(c, 16); c += b;
            b -= a; b ^= Integer.rotateLeft(a, 19); a += c;
            c -= b; c ^= Integer.rotateLeft(b, 4); b += a;
            length -= 12;
            o += 12;
        }
        switch (length) {
            case 12: c += (k[o + 11] & 0xff) << 24;
            case 11: c += (k[o + 10] & 0xff) << 16;
            case 10: c += (k[o + 9] & 0xff) << 8;
            case 9: c += k[o + 8] & 0xff;
            case 8: b += (k[o + 7] & 0xff) << 24;
            case 7: b += (k[o + 6] & 0xff) << 16;
            case 6: b += (k[o + 5] & 0xff) << 8;
            case 5: b += k[o + 4] & 0xff;
            case 4: a += (k[o + 3] & 0xff) << 24;
            case 3: a += (k[o + 2] & 0xff) << 16;
            case 2: a += (k[o + 1] & 0xff) << 8;
            case 1: a += k[o] & 0xff;
                break;
            case 0:
                return c;
        }
        c ^= b; c -= Integer.rotateLeft(b, 14);
        a ^= c; a -= Integer.rotateLeft(c, 11);
        b ^= a; b -= Integer.rotateLeft(a, 25);
        c ^= b; c -= Integer.rotateLeft(b, 16);
        a ^= c; a -= Integer.rotateLeft(c, 4);
        b ^= a; b -= Integer.rotateLeft(a, 14);
        c ^= b; c -= Integer.rotateLeft(b, 24);
        return c;
    }

    private static int le32(byte[] k, int o) {
        return (k[o] & 0xff) | (k[o + 1] & 0xff) << 8 | (k[o + 2] & 0xff) << 16 | (k[o + 3] & 0xff) << 24;
    }

    private ByteBuffer buf(long off, int len) throws IOException {
        byte[] got = src.read(off, len);
        if (got.length < len) throw new IOException("short read at " + off);
        return ByteBuffer.wrap(got).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void expect(ByteBuffer b, String sig) throws IOException {
        for (int i = 0; i < 4; i++) {
            if (b.get(i) != sig.charAt(i)) throw new IOException("expected " + sig);
        }
    }

    private static ByteBuffer slice(ByteBuffer b, int len) {
        ByteBuffer s = b.slice().order(ByteOrder.LITTLE_ENDIAN);
        s.limit(len);
        b.position(b.position() + len);
        return s;
    }

    private static int[] fill(int n, int v) {
        int[] a = new int[n];
        java.util.Arrays.fill(a, v);
        return a;
    }

    private static int u8(ByteBuffer b) {
        return b.get() & 0xff;
    }

    private static long uint(ByteBuffer b, int bytes) {
        long v = 0;
        for (int i = 0; i < bytes; i++) v |= (long) (b.get() & 0xff) << (8 * i);
        return v;
    }

    private static int bytesFor(long max) {
        int bits = 64 - Long.numberOfLeadingZeros(Math.max(1, max));
        return (bits + 7) / 8;
    }

    private static float[] toFloats(byte[] b) {
        float[] f = new float[b.length / 4];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(f);
        return f;
    }

    private static short[] toShorts(byte[] b) {
        short[] s = new short[b.length / 2];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s);
        return s;
    }
}
