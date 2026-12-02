package net.angw.mmcp.docsindex;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntPredicate;

/**
 * Okapi BM25 over chunks, with field weights: page title ×{@value #W_TITLE}, section heading ×{@value #W_SECTION},
 * text ×1. Immutable once built; {@link #write}/{@link #read} store it with the chunks and the page list in one
 * binary file ({@code index.bin}).
 */
public final class Bm25Index {
    static final int W_TITLE = 3;
    static final int W_SECTION = 2;
    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final int MAGIC = 0x4d4d4458; // "MMDX"
    private static final int VERSION = 1;
    /** Upper bounds for the counts in a file; far above any real pack (the largest has a few thousand pages). */
    private static final int MAX_ENTRIES = 1 << 20;
    private static final int MAX_TERMS = 1 << 22;

    /** A page of the pack: its path (without .md) and title. */
    public record PageInfo(String path, String title) {}

    public record Hit(int chunk, double score) {}

    private final List<Chunk> chunks;
    private final List<PageInfo> pages;
    private final String[] terms;   // sorted
    private final int[][] docs;     // per term: chunk ids, ascending
    private final int[][] freqs;    // per term: weighted term frequency
    private final int[] lengths;    // per chunk: weighted length
    private final double avgLength;

    private Bm25Index(List<Chunk> chunks, List<PageInfo> pages, String[] terms, int[][] docs, int[][] freqs, int[] lengths) {
        this.chunks = List.copyOf(chunks);
        this.pages = List.copyOf(pages);
        this.terms = terms;
        this.docs = docs;
        this.freqs = freqs;
        this.lengths = lengths;
        long sum = 0;
        for (int l : lengths) sum += l;
        this.avgLength = lengths.length == 0 ? 1 : Math.max(1, (double) sum / lengths.length);
    }

    public static Bm25Index build(List<Chunk> chunks, List<PageInfo> pages) {
        TreeMap<String, Map<Integer, Integer>> post = new TreeMap<>();
        int[] lengths = new int[chunks.size()];
        for (int id = 0; id < chunks.size(); id++) {
            Chunk c = chunks.get(id);
            Map<String, Integer> tf = new HashMap<>();
            add(tf, c.title(), W_TITLE);
            add(tf, c.section(), W_SECTION);
            add(tf, c.text(), 1);
            int len = 0;
            for (var e : tf.entrySet()) {
                post.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).put(id, e.getValue());
                len += e.getValue();
            }
            lengths[id] = len;
        }
        String[] terms = post.keySet().toArray(String[]::new);
        int[][] docs = new int[terms.length][];
        int[][] freqs = new int[terms.length][];
        for (int t = 0; t < terms.length; t++) {
            Map<Integer, Integer> m = post.get(terms[t]);
            docs[t] = new int[m.size()];
            freqs[t] = new int[m.size()];
            int i = 0;
            for (var e : m.entrySet()) {
                docs[t][i] = e.getKey();
                freqs[t][i] = e.getValue();
                i++;
            }
        }
        return new Bm25Index(chunks, pages, terms, docs, freqs, lengths);
    }

    private static void add(Map<String, Integer> tf, String text, int weight) {
        if (text == null || text.isEmpty()) return;
        for (String t : Tokenizer.terms(text)) tf.merge(t, weight, Integer::sum);
    }

    public List<Chunk> chunks() {
        return chunks;
    }

    public List<PageInfo> pages() {
        return pages;
    }

    public int termCount() {
        return terms.length;
    }

    /** Best chunks for {@code query}, highest score first; {@code accept} filters chunk ids (null = all). */
    public List<Hit> search(String query, int limit, IntPredicate accept) {
        List<String> q = Tokenizer.terms(query).stream().distinct().toList();
        if (q.isEmpty() || limit <= 0) return List.of();
        double[] score = new double[chunks.size()];
        boolean[] seen = new boolean[chunks.size()];
        int n = chunks.size();
        for (String term : q) {
            int t = Arrays.binarySearch(terms, term);
            if (t < 0) continue;
            int df = docs[t].length;
            double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
            for (int i = 0; i < df; i++) {
                int d = docs[t][i];
                double f = freqs[t][i];
                score[d] += idf * f * (K1 + 1) / (f + K1 * (1 - B + B * lengths[d] / avgLength));
                seen[d] = true;
            }
        }
        List<Hit> hits = new ArrayList<>();
        for (int d = 0; d < n; d++) {
            if (seen[d] && (accept == null || accept.test(d))) hits.add(new Hit(d, score[d]));
        }
        hits.sort((a, b) -> a.score != b.score ? Double.compare(b.score, a.score) : Integer.compare(a.chunk, b.chunk));
        return hits.size() > limit ? List.copyOf(hits.subList(0, limit)) : hits;
    }

    // ------------------------------------------------------------------ storage

    public void write(OutputStream os) throws IOException {
        DataOutputStream out = new DataOutputStream(os);
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeInt(pages.size());
        for (PageInfo p : pages) {
            str(out, p.path());
            str(out, p.title());
        }
        out.writeInt(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            str(out, c.page());
            str(out, c.title());
            str(out, c.section());
            str(out, c.anchor());
            str(out, c.text());
            out.writeInt(lengths[i]);
        }
        out.writeInt(terms.length);
        for (int t = 0; t < terms.length; t++) {
            str(out, terms[t]);
            out.writeInt(docs[t].length);
            for (int i = 0; i < docs[t].length; i++) {
                out.writeInt(docs[t][i]);
                out.writeInt(freqs[t][i]);
            }
        }
        out.flush();
    }

    /**
     * Reads what {@link #write} wrote. The file is checked as it is read: counts must be possible (nothing is allocated
     * from a count alone, so a damaged header cannot ask for gigabytes), terms sorted, and every posting must name a
     * chunk that exists, in ascending order. Anything else is an {@link IOException}.
     */
    public static Bm25Index read(InputStream is) throws IOException {
        try {
            return readChecked(new DataInputStream(is));
        } catch (EOFException e) {
            // DataInputStream's own EOFException has no message; say what it means for the file.
            throw new IOException("corrupt docs index (the file ends early)", e);
        }
    }

    private static Bm25Index readChecked(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("not an MMCP docs index");
        int v = in.readInt();
        if (v != VERSION) throw new IOException("unsupported docs index version " + v + " (this MMCP reads " + VERSION + ")");
        int np = count(in, "page", MAX_ENTRIES);
        List<PageInfo> pages = new ArrayList<>();
        for (int i = 0; i < np; i++) pages.add(new PageInfo(str(in), str(in)));
        int nc = count(in, "chunk", MAX_ENTRIES);
        List<Chunk> chunks = new ArrayList<>();
        List<Integer> lengthList = new ArrayList<>();
        for (int i = 0; i < nc; i++) {
            chunks.add(new Chunk(str(in), str(in), str(in), str(in), str(in)));
            int length = in.readInt();
            if (length < 0) throw new IOException("corrupt docs index (chunk length " + length + ")");
            lengthList.add(length);
        }
        int[] lengths = new int[nc];
        for (int i = 0; i < nc; i++) lengths[i] = lengthList.get(i);
        int nt = count(in, "term", MAX_TERMS);
        List<String> termList = new ArrayList<>();
        List<int[]> docList = new ArrayList<>();
        List<int[]> freqList = new ArrayList<>();
        for (int t = 0; t < nt; t++) {
            String term = str(in);
            if (t > 0 && term.compareTo(termList.get(t - 1)) <= 0) throw new IOException("corrupt docs index (terms are not sorted)");
            // A term stands in at most every chunk, each once: k is bounded by the chunks actually read.
            int k = in.readInt();
            if (k < 0 || k > nc) throw new IOException("corrupt docs index (" + k + " postings for " + nc + " chunks)");
            int[] d = new int[k];
            int[] f = new int[k];
            for (int i = 0; i < k; i++) {
                d[i] = in.readInt();
                f[i] = in.readInt();
                if (d[i] < 0 || d[i] >= nc || (i > 0 && d[i] <= d[i - 1])) throw new IOException("corrupt docs index (chunk id " + d[i] + ")");
                if (f[i] < 0) throw new IOException("corrupt docs index (term frequency " + f[i] + ")");
            }
            termList.add(term);
            docList.add(d);
            freqList.add(f);
        }
        return new Bm25Index(chunks, pages, termList.toArray(String[]::new), docList.toArray(int[][]::new), freqList.toArray(int[][]::new), lengths);
    }

    /** A count from the file: refused when it is negative or beyond what any docs pack holds. */
    private static int count(DataInputStream in, String what, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max) throw new IOException("corrupt docs index (" + what + " count " + n + ")");
        return n;
    }

    private static void str(DataOutputStream out, String s) throws IOException {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String str(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 16 << 20) throw new IOException("corrupt docs index (string length " + n + ")");
        byte[] b = in.readNBytes(n);
        if (b.length != n) throw new EOFException();
        return new String(b, StandardCharsets.UTF_8);
    }
}
