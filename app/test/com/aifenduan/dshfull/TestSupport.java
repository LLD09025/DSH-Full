package com.aifenduan.dshfull;

import com.aifenduan.dshfull.json.Json;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 测试小工具：断言、深度比较、fixture 读取。 */
public final class TestSupport {

    private TestSupport() {
    }

    public static int checks;
    public static int failures;

    public static void check(boolean condition, String name) {
        checks++;
        if (condition) {
            System.out.println("  ✓ " + name);
        } else {
            failures++;
            System.out.println("  ✗ " + name);
        }
    }

    public static void eq(Object expected, Object actual, String name) {
        if (deepEqual(expected, actual)) {
            check(true, name);
        } else {
            check(false, name + "（期望 " + Json.write(expected) + " 实际 " + Json.write(actual) + "）");
        }
    }

    /** 数字按数值比较（Long/Double 都可比），对象/数组递归。 */
    public static boolean deepEqual(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a instanceof Number && b instanceof Number) {
            return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        }
        if (a instanceof Map && b instanceof Map) {
            Map<?, ?> ma = (Map<?, ?>) a;
            Map<?, ?> mb = (Map<?, ?>) b;
            if (!ma.keySet().equals(mb.keySet())) {
                return false;
            }
            for (Object key : ma.keySet()) {
                if (!deepEqual(ma.get(key), mb.get(key))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<?> la = (List<?>) a;
            List<?> lb = (List<?>) b;
            if (la.size() != lb.size()) {
                return false;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!deepEqual(la.get(i), lb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return a.equals(b);
    }

    public static File fixturesDir() {
        String override = System.getenv("FIXTURES_DIR");
        File dir = override != null && !override.isEmpty()
                ? new File(override) : new File("test/fixtures");
        if (!dir.isDirectory()) {
            // 允许从 app/ 的父目录或 app/ 目录运行
            File alt = new File("app/test/fixtures");
            if (alt.isDirectory()) {
                dir = alt;
            }
        }
        return dir;
    }

    /** 读某场景某一方向（in/out）的原始协议行。 */
    public static List<String> loadLines(String scenario, String side) throws IOException {
        File file = new File(new File(fixturesDir(), scenario), side + ".jsonl");
        if (!file.isFile()) {
            throw new IOException("缺 fixture：" + file.getAbsolutePath());
        }
        List<String> lines = new ArrayList<String>();
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        return lines;
    }

    /** 读某场景某一方向的已解析帧。 */
    public static List<Map<String, Object>> loadFrames(String scenario, String side) throws IOException {
        List<Map<String, Object>> frames = new ArrayList<Map<String, Object>>();
        for (String line : loadLines(scenario, side)) {
            Object parsed;
            try {
                parsed = Json.parse(line);
            } catch (Json.JsonException e) {
                throw new IOException("fixture 不是合法 JSON：" + line, e);
            }
            Map<String, Object> frame = Json.asObject(parsed);
            if (frame == null) {
                throw new IOException("fixture 帧不是对象：" + line);
            }
            frames.add(frame);
        }
        return frames;
    }

    public static int summary(String title) {
        System.out.println();
        System.out.println(title + "：" + (checks - failures) + "/" + checks + " 通过，失败 " + failures);
        return failures;
    }
}
