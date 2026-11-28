package com.jay.kidguard.data;

import com.jay.kidguard.core.QuestionValidator;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/** 内置演示题库自检：全部题目合法、答案不泄露到孩子视图。 */
public class BuiltinQuestionBankTest {

    @Test
    public void allBuiltinQuestionsValid() {
        List<String> errors = BuiltinQuestionBank.validateAll();
        assertTrue("题库校验失败: " + errors, errors.isEmpty());
        assertTrue(BuiltinQuestionBank.size() >= 8);
    }

    @Test
    public void childViewNeverLeaksAnswer() {
        BuiltinQuestionBank.Item first = BuiltinQuestionBank.first();
        QuestionValidator.QuestionView view = BuiltinQuestionBank.childView(first);
        boolean leaks = false;
        for (java.lang.reflect.Field f : QuestionValidator.QuestionView.class.getDeclaredFields()) {
            if (f.getName().toLowerCase().contains("answer")) leaks = true;
        }
        assertFalse("孩子视图不得含答案索引", leaks);
        assertNotNull(view.stem);
        assertEquals(first.options.size(), view.options.size());
    }

    @Test
    public void answerCheckCorrect() {
        BuiltinQuestionBank.Item it = BuiltinQuestionBank.first();
        assertTrue(BuiltinQuestionBank.isCorrect(it, it.answerIndex));
        int wrong = (it.answerIndex + 1) % it.options.size();
        assertFalse(BuiltinQuestionBank.isCorrect(it, wrong));
    }

    @Test
    public void nextByPointAvoidsSameQuestion() {
        BuiltinQuestionBank.Item first = BuiltinQuestionBank.first();
        BuiltinQuestionBank.Item next = BuiltinQuestionBank.nextByPoint(first.point, first.id);
        assertNotEquals(first.id, next.id);          // 同知识点换题，不重复
        assertEquals(first.point, next.point);
    }
}
