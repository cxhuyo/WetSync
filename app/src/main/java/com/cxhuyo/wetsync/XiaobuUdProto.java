package com.cxhuyo.wetsync;

import java.util.ArrayList;
import java.util.List;

/**
 * 小布输入法 1.10.24 个人词库 Protobuf v2（format=release/1.1）→ 明文 JSON 适配层。
 *
 * 1.9.x 的 userDictSyncExport(String) 直接产出明文 JSON；1.10.24 改为 ()byte[] 返回
 * Protobuf，而 userDictSyncImport(byte[]) 同时接受 JSON 与 Protobuf（已实机验证）。
 * 因此模块只需在导出侧把 Protobuf 翻回同构 JSON，上层全部逻辑（词库同步、合并、
 * 审计、塌库看门狗、词库管理页、诊断命令）即可原样工作，行为与 1.9.x 一致。
 *
 * Protobuf 结构（由实机导出 727821B / 30151 条词条解析确认）：
 *   top: f1="release/1.1"  f2="024066d"  f3="v1.1.0-0"  f4=<meta>  f5=Entry*
 *   Entry: f1=bytes(u16[] 字/音 ID)  f2=varint(type,恒 1)
 *          f3=fixed32(timestamp)     f4=varint(commits,缺省 1)
 *          f5=submessage(来源标记)
 *
 * 字符/拼音由 {@link XiaobuUdIdMap} 按 ID 还原；未收录 ID 的整条词跳过而不是猜测，
 * 避免生成错字再回灌污染宿主词库（宿主导入是合并语义，跳过不会影响原词）。
 */
final class XiaobuUdProto {

    static final class Info {
        int entries;      // Protobuf 里精确词条数
        int decoded;      // 成功还原成 JSON 的词条数
        int skipped;      // 含未知 ID 跳过的词条数
    }

    private static final class Field {
        final int num, wire;
        final long varint;
        final byte[] data;
        Field(int num, int wire, long varint, byte[] data) {
            this.num = num; this.wire = wire; this.varint = varint; this.data = data;
        }
    }

    private static List<Field> parse(byte[] d, int start, int end) {
        List<Field> out = new ArrayList<>();
        int p = start;
        while (p < end) {
            long tag = 0;
            int shift = 0;
            boolean ok = false;
            while (p < end && shift < 35) {
                int b = d[p++] & 0xFF;
                tag |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) { ok = true; break; }
                shift += 7;
            }
            if (!ok || tag == 0 || (tag >>> 3) > 100000) break;
            int num = (int) (tag >>> 3), wire = (int) (tag & 7);
            if (wire == 0) {
                long v = 0; shift = 0; ok = false;
                while (p < end && shift < 70) {
                    int b = d[p++] & 0xFF;
                    v |= (long) (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) { ok = true; break; }
                    shift += 7;
                }
                if (!ok) break;
                out.add(new Field(num, wire, v, null));
            } else if (wire == 2) {
                long ln = 0; shift = 0; ok = false;
                while (p < end && shift < 35) {
                    int b = d[p++] & 0xFF;
                    ln |= (long) (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) { ok = true; break; }
                    shift += 7;
                }
                if (!ok || ln < 0 || ln > end - p) break;
                out.add(new Field(num, wire, 0, java.util.Arrays.copyOfRange(d, p, (int) (p + ln))));
                p += (int) ln;
            } else if (wire == 5) {
                if (p + 4 > end) break;
                out.add(new Field(num, wire, 0, java.util.Arrays.copyOfRange(d, p, p + 4)));
                p += 4;
            } else if (wire == 1) {
                if (p + 8 > end) break;
                out.add(new Field(num, wire, 0, java.util.Arrays.copyOfRange(d, p, p + 8)));
                p += 8;
            } else {
                break;
            }
        }
        return out;
    }

    static Info inspect(byte[] d) {
        Info info = new Info();
        if (d == null || d.length < 16 || d[0] == '{') return info;
        for (Field f : parse(d, 0, d.length)) {
            if (f.num == 5 && f.wire == 2) info.entries++;
        }
        return info;
    }

    /** 把 Protobuf v2 导出转成与 1.9.x 完全同构的 JSON */
    static String toJson(byte[] d, Info info) {
        if (info == null) info = inspect(d);
        StringBuilder cn = new StringBuilder();
        StringBuilder en = new StringBuilder();
        for (Field f : parse(d, 0, d.length)) {
            if (f.num != 5 || f.wire != 2) continue;
            info.entries++;
            List<Field> ef = parse(f.data, 0, f.data.length);
            byte[] idsBytes = null;
            long ts = 0, commits = 1;
            for (Field e : ef) {
                if (e.num == 1 && e.wire == 2) idsBytes = e.data;
                else if (e.num == 3 && e.wire == 5) ts = le32(e.data);
                else if (e.num == 4 && e.wire == 0) commits = e.varint;
            }
            if (idsBytes == null || idsBytes.length < 2) { info.skipped++; continue; }
            int n = idsBytes.length / 2;
            int[] ids = new int[n];
            StringBuilder word = new StringBuilder();
            StringBuilder py = new StringBuilder();
            boolean allKnown = true;
            boolean cjk = false;
            for (int i = 0; i < n; i++) {
                int id = (idsBytes[2 * i] & 0xFF) | ((idsBytes[2 * i + 1] & 0xFF) << 8);
                ids[i] = id;
                if (!XiaobuUdIdMap.has(id)) { allKnown = false; break; }
                char c = XiaobuUdIdMap.character(id);
                word.append(c);
                if (c >= 0x4E00 && c <= 0x9FFF) cjk = true;
                String syl = XiaobuUdIdMap.syllable(id);
                if (py.length() > 0) py.append(' ');
                py.append(syl);
            }
            if (!allKnown) { info.skipped++; continue; }
            if (ts <= 0) ts = System.currentTimeMillis() / 1000;
            StringBuilder add = cjk ? cn : en;
            if (add.length() > 0) add.append(',');
            add.append(buildEntry(word.toString(), py.toString(), cjk, ts, commits));
            info.decoded++;
        }
        return "{\"core_version\":\"v1.1.0-0\",\"format_version\":\"3\",\"language_dict\":{"
                + "\"cn_words\":[" + cn + "],\"en_words\":[" + en + "]}}";
    }

    private static String buildEntry(String word, String py, boolean cjk, long ts, long commits) {
        if (cjk) {
            return "{\"word\":\"" + XiaobuDictSync.escPub(word + "(" + py + ")")
                    + "\",\"type\":1,\"timestamp\":" + ts
                    + ",\"commits\":" + commits
                    + ",\"commits_by_spelling\":{\""
                    + XiaobuDictSync.escPub(py.replace(' ', '_')) + "\":" + commits + "}}";
        }
        return "{\"word\":\"" + XiaobuDictSync.escPub(word + "(" + word + ")")
                + "\",\"type\":1,\"timestamp\":" + ts
                + ",\"commits\":" + commits + "}";
    }

    private static long le32(byte[] b) {
        return (b[0] & 0xFFL) | ((b[1] & 0xFFL) << 8)
                | ((b[2] & 0xFFL) << 16) | ((b[3] & 0xFFL) << 24);
    }

    // ─────────────────────── JSON → Protobuf v2 ───────────────────────

    /** 将同构 JSON 编码回 1.10.24 的 Protobuf v2，供 userDictSyncImport(byte[]) 使用。
     *  templatePb 为最近一次原始导出，用来复用顶层头（format/core_version/meta）；可为 null。 */
    static byte[] fromJson(String json, byte[] templatePb) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        boolean hasHeader = false;
        if (templatePb != null && templatePb.length > 16 && templatePb[0] != '{') {
            for (Field f : parse(templatePb, 0, templatePb.length)) {
                if (f.num == 5) continue;
                if (f.wire == 2) writeBytes(out, f.num, f.data);
                else if (f.wire == 0) writeVarint(out, f.num, f.varint);
                else if (f.wire == 5) writeFixed32(out, f.num, f.data);
                else if (f.wire == 1) writeFixed64(out, f.num, f.data);
                hasHeader = true;
            }
        }
        if (!hasHeader) {
            writeBytes(out, 1, "release/1.1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            writeBytes(out, 2, "024066d".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            writeBytes(out, 3, "v1.1.0-0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        encodeArray(json, "cn_words", out);
        encodeArray(json, "en_words", out);
        return out.toByteArray();
    }

    private static void encodeArray(String json, String key, java.io.ByteArrayOutputStream out) {
        int k = json.indexOf("\"" + key + "\"");
        if (k < 0) return;
        int arr = json.indexOf('[', k);
        if (arr < 0) return;
        int p = arr + 1;
        while (p < json.length()) {
            int objStart = json.indexOf('{', p);
            if (objStart < 0) break;
            int objEnd = matchBrace(json, objStart);
            if (objEnd < 0) break;
            String obj = json.substring(objStart, objEnd + 1);
            String raw = strField(obj, "word");
            long ts = numField(obj, "timestamp");
            long commits = numField(obj, "commits");
            if (!raw.isEmpty()) encodeEntry(raw, ts, commits, out);
            p = objEnd + 1;
            int next = json.indexOf('{', p);
            int close = json.indexOf(']', p);
            if (next < 0 || (close >= 0 && close < next)) break;
        }
    }

    /** 与 encodeEntry 完全一致的可编码性判定，供合并阶段前置过滤使用 */
    static boolean canEncode(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        String base = raw, py = "";
        int lp = raw.lastIndexOf('(');
        if (lp > 0 && raw.endsWith(")")) {
            base = raw.substring(0, lp);
            py = raw.substring(lp + 1, raw.length() - 1).trim();
        }
        String[] syl = py.isEmpty() ? new String[0] : py.toLowerCase(java.util.Locale.US).split("\\s+");
        boolean aligned = syl.length == base.length();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            String s = aligned ? syl[i] : (c < 0x7f ? String.valueOf(c).toLowerCase(java.util.Locale.US) : "");
            if (XiaobuUdIdMap.idOf(c, s) < 0) return false;
        }
        return true;
    }

    private static void encodeEntry(String raw, long ts, long commits,
                                    java.io.ByteArrayOutputStream out) {
        if (!canEncode(raw)) return;   // 有一个字无法编码就整条跳过，避免写入错词
        String base = raw, py = "";
        int lp = raw.lastIndexOf('(');
        if (lp > 0 && raw.endsWith(")")) {
            base = raw.substring(0, lp);
            py = raw.substring(lp + 1, raw.length() - 1).trim();
        }
        String[] syl = py.isEmpty() ? new String[0] : py.toLowerCase(java.util.Locale.US).split("\\s+");
        boolean aligned = syl.length == base.length();
        java.io.ByteArrayOutputStream ids = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            String s = aligned ? syl[i] : (c < 0x7f ? String.valueOf(c).toLowerCase(java.util.Locale.US) : "");
            int id = XiaobuUdIdMap.idOf(c, s);
            ids.write(id & 0xFF);
            ids.write((id >>> 8) & 0xFF);
        }
        if (ids.size() == 0) return;
        java.io.ByteArrayOutputStream e = new java.io.ByteArrayOutputStream();
        writeVarint(e, 2, 1);                       // type
        writeFixed32Le(e, 3, (int) ts);             // timestamp
        if (commits <= 0) commits = 1;
        writeVarint(e, 4, commits);
        writeBytes(e, 5, new byte[]{0x08, 0x01}); // f5 = { f1: 1 } 来源标记
        byte[] idBytes = ids.toByteArray();
        byte[] eb = e.toByteArray();
        java.io.ByteArrayOutputStream entry = new java.io.ByteArrayOutputStream();
        writeBytes(entry, 1, idBytes);
        // 其它字段按原顺序拼在 f1 之后
        entry.write(eb, 0, eb.length);
        writeBytes(out, 5, entry.toByteArray());
    }

    private static void writeVarint(java.io.ByteArrayOutputStream o, int num, long v) {
        writeRawVarint(o, ((long) num << 3) | 0);
        writeRawVarint(o, v);
    }

    private static void writeBytes(java.io.ByteArrayOutputStream o, int num, byte[] b) {
        writeRawVarint(o, ((long) num << 3) | 2);
        writeRawVarint(o, b.length);
        o.write(b, 0, b.length);
    }

    private static void writeFixed32(java.io.ByteArrayOutputStream o, int num, byte[] b) {
        writeRawVarint(o, ((long) num << 3) | 5);
        o.write(b, 0, 4);
    }

    private static void writeFixed64(java.io.ByteArrayOutputStream o, int num, byte[] b) {
        writeRawVarint(o, ((long) num << 3) | 1);
        o.write(b, 0, 8);
    }

    private static void writeFixed32Le(java.io.ByteArrayOutputStream o, int num, int v) {
        writeRawVarint(o, ((long) num << 3) | 5);
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 24) & 0xFF);
    }

    private static void writeRawVarint(java.io.ByteArrayOutputStream o, long v) {
        while ((v & ~0x7FL) != 0) {
            o.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        o.write((int) v);
    }

    private static int matchBrace(String s, int open) {
        int depth = 0;
        boolean inStr = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') i++;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static String strField(String obj, String name) {
        int i = obj.indexOf("\"" + name + "\":\"");
        if (i < 0) return "";
        int s = i + name.length() + 4;
        StringBuilder sb = new StringBuilder();
        for (int p = s; p < obj.length(); p++) {
            char c = obj.charAt(p);
            if (c == '\\' && p + 1 < obj.length()) {
                char n = obj.charAt(++p);
                if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else if (c == '"') break;
            else sb.append(c);
        }
        return sb.toString();
    }

    private static long numField(String obj, String name) {
        int i = obj.indexOf("\"" + name + "\":");
        if (i < 0) return 0;
        int p = i + name.length() + 3;
        long v = 0;
        while (p < obj.length() && Character.isDigit(obj.charAt(p))) {
            v = v * 10 + (obj.charAt(p++) - '0');
        }
        return v;
    }
}
