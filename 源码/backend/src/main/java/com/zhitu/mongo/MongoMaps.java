package com.zhitu.mongo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 写入 MongoDB 前对自由结构做一次键名净化。
 *
 * <p>MongoDB 的文档键不允许出现 {@code .}，也不允许以 {@code $} 开头，
 * 而 AI 产出的 JSON 树、用户在线编辑的简历内容都是「模型/用户说了算」的结构。
 * 正常情况下键名由 Prompt 与白名单约束，不会踩线；但一旦踩线，驱动会直接抛
 * {@code Map keys cannot contain '.'}，整次保存失败、用户内容丢失。
 * 这里在落库前把这类键名替换掉，宁可键名变形，也不能把用户的成果写丢。
 */
public final class MongoMaps {

    private MongoMaps() {
    }

    /** 返回净化后的新 Map，不修改入参 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> sanitize(Map<String, Object> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (source == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String key = safeKey(entry.getKey());
            Object value = entry.getValue();
            if (value instanceof Map) {
                value = sanitize((Map<String, Object>) value);
            } else if (value instanceof List) {
                value = sanitizeList((List<Object>) value);
            }
            out.put(key, value);
        }
        return out;
    }

    private static List<Object> sanitizeList(List<Object> list) {
        List<Object> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) item;
                out.add(sanitize(map));
            } else if (item instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> nested = (List<Object>) item;
                out.add(sanitizeList(nested));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    private static String safeKey(String key) {
        if (key == null || key.isEmpty()) {
            return "_";
        }
        String k = key.replace('.', '_');
        while (k.startsWith("$")) {
            k = "_" + k.substring(1);
        }
        return k;
    }
}
