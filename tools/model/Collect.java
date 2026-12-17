import com.honeybadger.lightningwatch.GlmReader;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Collects lightning flashes from NOAA's public GOES archive as training
 * data, with the same {@link GlmReader} the app uses.
 *
 *   Collect stats FILE.nc...                 what app-style reads cost, in order
 *   Collect fetch BUCKET OUTDIR WINDOWS.txt  one .bin per window
 *
 * WINDOWS.txt has one "YYYY-MM-DDTHH hours" per line. Output records are
 * big-endian {long timeMillis, float lat, float lon}.
 */
public final class Collect {
    // Continental US plus nearby waters.
    static final double S = 20, N = 52, W = -128, E = -64;
    static final Pattern KEY = Pattern.compile("<Key>([^<]+\\.nc)</Key>");
    static final Pattern START = Pattern.compile("_s(\\d{4})(\\d{3})(\\d{2})(\\d{2})(\\d{2})(\\d)_");
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public static void main(String[] a) throws Exception {
        if (a.length >= 2 && a[0].equals("stats")) for (int i = 1; i < a.length; i++) stats(Path.of(a[i]));
        else if (a.length == 4 && a[0].equals("fetch")) fetch(a[1], Path.of(a[2]), Path.of(a[3]));
        else throw new IllegalArgumentException("see the class comment for usage");
    }

    static GlmReader.Source memory(byte[] d) {
        return (off, len) -> {
            if (off >= d.length) throw new IOException("past end");
            return java.util.Arrays.copyOfRange(d, (int) off, (int) Math.min(d.length, off + len));
        };
    }

    static final GlmReader.Layout LAYOUT = new GlmReader.Layout();

    static void stats(Path p) throws IOException {
        byte[] d = Files.readAllBytes(p);
        GlmReader.Source mem = memory(d);
        GlmReader.Source log = new GlmReader.Source() {
            public byte[] read(long off, int len) throws IOException {
                
                return mem.read(off, len);
            }
            public byte[][] readMany(long[] o, int[] l) throws IOException {
                                return GlmReader.Source.super.readMany(o, l);
            }
        };
        GlmReader.CachingSource c = new GlmReader.CachingSource(log, 1024, LAYOUT);
        c.warmUp();
        int n = new GlmReader(c).readFlashes().lat.length;
        c.learn();
        System.out.printf("%d flashes, %d requests, %d round trips, %d of %d bytes%n",
                n, c.requests, c.roundTrips, c.bytesFetched, d.length);
    }

    static byte[] get(String url) throws Exception {
        for (int tries = 0; ; tries++) {
            try {
                HttpResponse<byte[]> r = HTTP.send(
                        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " " + url);
                return r.body();
            } catch (IOException e) {
                if (tries == 4) throw e;
                Thread.sleep(1000L << tries);
            }
        }
    }

    static long startMillis(String key) {
        Matcher m = START.matcher(key);
        if (!m.find()) throw new IllegalArgumentException(key);
        return LocalDateTime.of(Integer.parseInt(m.group(1)), 1, 1, Integer.parseInt(m.group(3)),
                        Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)))
                .plusDays(Integer.parseInt(m.group(2)) - 1).toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    static void fetch(String bucket, Path out, Path windows) throws Exception {
        Files.createDirectories(out);
        ExecutorService pool = Executors.newFixedThreadPool(48);
        for (String line : Files.readAllLines(windows)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.trim().split("\\s+");
            Path dst = out.resolve(bucket + "_" + f[0] + ".bin");
            if (Files.exists(dst)) continue;
            LocalDateTime t0 = LocalDateTime.parse(f[0] + ":00");
            List<String> keys = new ArrayList<>();
            for (int h = 0; h < Integer.parseInt(f[1]); h++) {
                LocalDateTime t = t0.plusHours(h);
                String url = String.format("https://%s.s3.amazonaws.com/?list-type=2&prefix=GLM-L2-LCFA/%04d/%03d/%02d/",
                        bucket, t.getYear(), t.getDayOfYear(), t.getHour());
                Matcher m = KEY.matcher(new String(get(url)));
                while (m.find()) keys.add(m.group(1));
            }
            AtomicInteger bad = new AtomicInteger();
            List<Future<GlmReader.Flashes>> jobs = new ArrayList<>();
            for (String k : keys) {
                jobs.add(pool.submit(() -> {
                    try {
                        return new GlmReader(new GlmReader.CachingSource(
                                memory(get("https://" + bucket + ".s3.amazonaws.com/" + k)), 1024)).readFlashes();
                    } catch (IOException e) {
                        bad.incrementAndGet();
                        return null;
                    }
                }));
            }
            Path tmp = out.resolve(dst.getFileName() + ".part");
            int n = 0;
            try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                for (int i = 0; i < keys.size(); i++) {
                    GlmReader.Flashes fl = jobs.get(i).get();
                    if (fl == null) continue;
                    long t = startMillis(keys.get(i)) + 10_000L;
                    for (int j = 0; j < fl.lat.length; j++) {
                        if (fl.quality[j] != 0) continue;
                        float la = fl.lat[j], lo = fl.lon[j];
                        if (!(la >= S && la <= N && lo >= W && lo <= E)) continue;
                        o.writeLong(t);
                        o.writeFloat(la);
                        o.writeFloat(lo);
                        n++;
                    }
                }
            }
            Files.move(tmp, dst);
            System.out.printf("%s: %d files, %d unreadable, %d flashes%n", f[0], keys.size(), bad.get(), n);
        }
        pool.shutdown();
    }
}
