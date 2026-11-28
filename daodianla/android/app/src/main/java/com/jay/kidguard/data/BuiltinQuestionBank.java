package com.jay.kidguard.data;

import com.jay.kidguard.core.QuestionValidator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 内置演示题库（MVP）。仅自建题，无版权风险。
 * 设计文档 §4.1 I2 / D4：正式 540 题库走 JSON 导入；此处为自检/真机演示用的最小集。
 * 题目对象直接构造 QuestionValidator.Question，便于复用其校验与防泄题视图。
 */
public final class BuiltinQuestionBank {

    public static final class Item {
        public final String id;
        public final String point;
        public final String stem;
        public final List<String> options;
        public final int answerIndex;

        public Item(String id, String point, String stem, int answerIndex, String... options) {
            this.id = id;
            this.point = point;
            this.stem = stem;
            this.options = Arrays.asList(options);
            this.answerIndex = answerIndex;
        }
    }

    private static final List<Item> ITEMS = new ArrayList<>();

    static {
        // 数学 · 一元二次方程判别式
        ITEMS.add(new Item("math-g8-0001", "一元二次方程根的判别式",
                "方程 x²-4x+4=0 的根的情况是？", 1,
                "两个不等实根", "两个相等实根", "无实根", "无法确定"));
        ITEMS.add(new Item("math-g8-0002", "一元二次方程根的判别式",
                "若方程 x²-2x+m=0 有两个不等实根，则 m 的取值范围是？", 2,
                "m>1", "m=1", "m<1", "m≤1"));
        // 数学 · 勾股定理
        ITEMS.add(new Item("math-g8-0003", "勾股定理",
                "直角三角形两直角边为 3 和 4，斜边长为？", 0,
                "5", "6", "7", "√7"));
        ITEMS.add(new Item("math-g8-0004", "勾股定理",
                "下列各组数能构成直角三角形的是？", 3,
                "2,3,4", "1,2,3", "4,5,6", "5,12,13"));
        // 英语 · 现在完成时
        ITEMS.add(new Item("en-g8-0001", "现在完成时",
                "I ___ already ___ my homework.", 1,
                "have / finish", "have / finished", "has / finished", "did / finish"));
        ITEMS.add(new Item("en-g8-0002", "现在完成时",
                "He has lived here ___ 2010.", 2,
                "for", "in", "since", "at"));
        // 物理 · 欧姆定律
        ITEMS.add(new Item("phy-g9-0001", "欧姆定律",
                "导体两端电压 6V，电阻 3Ω，电流为？", 0,
                "2A", "18A", "0.5A", "9A"));
        ITEMS.add(new Item("phy-g9-0002", "欧姆定律",
                "电压不变，电阻增大为原来的 2 倍，电流变为？", 1,
                "原来的2倍", "原来的1/2", "不变", "原来的4倍"));
        // 语文 · 病句辨析
        ITEMS.add(new Item("cn-g8-0001", "病句辨析",
                "下列句子没有语病的一项是？", 2,
                "通过这次活动，使我明白了道理", "他大约可能来了", "我们要发扬优良传统", "能否成功取决于努力"));
    }

    private BuiltinQuestionBank() {}

    /** 题库自检：全部题目必须通过 QuestionValidator。 */
    public static List<String> validateAll() {
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < ITEMS.size(); i++) {
            Item it = ITEMS.get(i);
            QuestionValidator.Question q = new QuestionValidator.Question(
                    it.id, it.point, "choice", it.options, it.answerIndex, i + 1);
            QuestionValidator.ValidationResult r = QuestionValidator.validate(q);
            if (!r.ok) errors.add("题 " + it.id + " 第" + r.lineNo + "行: " + r.reason);
        }
        return errors;
    }

    public static int size() { return ITEMS.size(); }

    /** 按知识点取下一题（答错换同知识点题）；找不到同知识点则取任意其他题。 */
    public static Item nextByPoint(String point, String excludeId) {
        for (Item it : ITEMS) {
            if (it.point.equals(point) && !it.id.equals(excludeId)) return it;
        }
        for (Item it : ITEMS) {
            if (!it.id.equals(excludeId)) return it;
        }
        return ITEMS.get(0);
    }

    public static Item get(String id) {
        for (Item it : ITEMS) if (it.id.equals(id)) return it;
        return null;
    }

    public static Item first() { return ITEMS.get(0); }

    /** 孩子视图：绝不含 answerIndex（防泄题）。 */
    public static QuestionValidator.QuestionView childView(Item it) {
        return QuestionValidator.toChildView(
                new QuestionValidator.Question(it.id, it.point, "choice", it.options, it.answerIndex, 0),
                it.stem);
    }

    /** 判题：由受信任层比对 answerIndex，产物交给 VerdictEngine。 */
    public static boolean isCorrect(Item it, int optionIndex) {
        return it.answerIndex == optionIndex;
    }
}
