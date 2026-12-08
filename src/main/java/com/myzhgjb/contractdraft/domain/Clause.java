package com.myzhgjb.contractdraft.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一条合同条款。
 *
 * <p>条款由模板生成，模板里用 <code>${var}</code> 占位。填充时不做任何猜测：
 * 变量缺失就原样保留占位符，并把缺失变量名报给上层——缺一个金额变量的合同
 * 绝不能进入下一步。</p>
 */
public class Clause {

    private static final Pattern VAR = Pattern.compile("\\$\\{([a-zA-Z0-9_]+)}");

    private final String code;
    private final String chapter;
    private final String title;
    private final String template;
    private String body;

    public Clause(String code, String chapter, String title, String template) {
        this.code = code;
        this.chapter = chapter;
        this.title = title;
        this.template = template;
        this.body = template;
    }

    public String getCode() { return code; }
    public String getChapter() { return chapter; }
    public String getTitle() { return title; }
    public String getTemplate() { return template; }
    public String getBody() { return body; }

    /** 模板里声明的变量名（去重，保持出现顺序） */
    public List<String> declaredVars() {
        List<String> list = new ArrayList<>();
        Matcher m = VAR.matcher(template);
        while (m.find()) {
            if (!list.contains(m.group(1))) {
                list.add(m.group(1));
            }
        }
        return list;
    }

    /** 用当前变量渲染正文，返回仍然缺失的变量。 */
    public List<String> apply(Map<String, String> vars) {
        List<String> missing = new ArrayList<>();
        Matcher m = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            // 先补上占位符之前的固定文本，再替换占位符本身
            sb.append(template, last, m.start());
            String name = m.group(1);
            String value = vars.get(name);
            if (value == null || value.isBlank()) {
                missing.add(name);
                sb.append(m.group(0));
            } else {
                sb.append(value);
            }
            last = m.end();
        }
        sb.append(template.substring(last));
        this.body = sb.toString();
        return missing;
    }

    /** 正文里残留的占位符（说明变量没填全） */
    public List<String> unfilledVars() {
        List<String> list = new ArrayList<>();
        Matcher m = VAR.matcher(body == null ? "" : body);
        while (m.find()) {
            if (!list.contains(m.group(1))) {
                list.add(m.group(1));
            }
        }
        return list;
    }

    public void revise(String newBody) {
        this.body = newBody;
    }

    /** 从检查点恢复时直接覆盖正文 */
    public void restore(String restoredBody) {
        if (restoredBody != null) {
            this.body = restoredBody;
        }
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("chapter", chapter);
        m.put("title", title);
        m.put("body", body);
        m.put("template", template);
        m.put("declaredVars", declaredVars());
        m.put("missingVars", unfilledVars());
        m.put("bodyLength", body == null ? 0 : body.length());
        return m;
    }
}
