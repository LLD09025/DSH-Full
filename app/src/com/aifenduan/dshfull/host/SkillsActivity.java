package com.aifenduan.dshfull.host;

import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 技能页：真实 {@code host/skills/list}；详情用 {@code host/skills/get}。
 *
 * <p>运行时没挂载 skills.get 时如实说明"详情不可用"，只用列表字段展示；不编造内容。</p>
 */
public class SkillsActivity extends HostPageActivity {

    private final List<HostData.SkillItem> items = new ArrayList<HostData.SkillItem>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_skills);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= 0 && position < items.size()) {
                        showSkill(items.get(position));
                    }
                }
            });

            bindBack();
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
                }
            });
            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "SkillsActivity");
        }
    }

    private void refresh() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<List<HostData.SkillItem>>() {
            @Override
            public List<HostData.SkillItem> run() throws Exception {
                return HostData.listSkills();
            }
        }, new Done<List<HostData.SkillItem>>() {
            @Override
            public void onResult(List<HostData.SkillItem> value) {
                render(value);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                items.clear();
                setCaption(HostApiProvider.get().describe());
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
            }
        });
    }

    private void render(List<HostData.SkillItem> skills) {
        items.clear();
        items.addAll(skills);
        List<CardItem> cards = new ArrayList<CardItem>();
        for (HostData.SkillItem skill : items) {
            StringBuilder subtitle = new StringBuilder();
            if (skill.description != null && !skill.description.isEmpty()) {
                subtitle.append(skill.description);
            }
            if (skill.source != null && !skill.source.isEmpty()) {
                if (subtitle.length() > 0) {
                    subtitle.append(" · ");
                }
                subtitle.append(skill.source);
            }
            cards.add(new CardItem(skill.name, subtitle.toString(), 0, skill));
        }
        cardAdapter.setItems(cards);
        setCaption(HostApiProvider.get().describe() + " · 技能 " + items.size() + " 个 · host/skills/list");
        if (items.isEmpty()) {
            setListState(STATE_EMPTY, "运行时没有安装技能",
                    "Host 返回的技能列表为空。这是真实结果，不是加载失败。", null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void showSkill(final HostData.SkillItem skill) {
        StringBuilder base = new StringBuilder();
        base.append("name：").append(skill.name).append('\n');
        if (skill.description != null) {
            base.append("description：").append(skill.description).append('\n');
        }
        if (skill.source != null) {
            base.append("source：").append(skill.source).append('\n');
        }
        setCaption("正在读取技能详情：" + skill.name + " …");
        runAsync(new Job<Map<String, Object>>() {
            @Override
            public Map<String, Object> run() throws Exception {
                return HostData.getSkill(skill.name);
            }
        }, new Done<Map<String, Object>>() {
            @Override
            public void onResult(Map<String, Object> detail) {
                setCaption(HostApiProvider.get().describe() + " · 技能 " + items.size() + " 个 · host/skills/list");
                String text = Json.write(detail);
                if (text.length() > 3000) {
                    text = text.substring(0, 3000) + "…";
                }
                showScrollableText(skill.name, base + "\nhost/skills/get：\n" + text);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                setCaption(HostApiProvider.get().describe() + " · 技能 " + items.size() + " 个 · host/skills/list");
                String reason = errorText(error);
                showMessage(skill.name, base + "\nhost/skills/get 不可用：" + reason
                        + "\n\n（列表数据来自 host/skills/list，是真实的；详情方法运行时没挂载就不编造。）");
            }
        });
    }
}
