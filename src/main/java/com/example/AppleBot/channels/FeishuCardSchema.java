package com.example.AppleBot.channels;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 飞书卡片 Card JSON 2.0 协议键名、组件标签与通用构建原语。
 */
final class FeishuCardSchema {

    static final String SCHEMA_VERSION = "2.0";
    static final String CALLBACK_CARD_TYPE_RAW = "raw";

    static final String TEMPLATE_BLUE = "blue";
    static final String TEMPLATE_ORANGE = "orange";
    static final String TEMPLATE_GREEN = "green";
    static final String TEMPLATE_GREY = "grey";

    // Card JSON 2.0 结构字段
    static final String KEY_SCHEMA = "schema";
    static final String KEY_CONFIG = "config";
    static final String KEY_STREAMING_MODE = "streaming_mode";
    static final String KEY_SUMMARY = "summary";
    static final String KEY_HEADER = "header";
    static final String KEY_TITLE = "title";
    static final String KEY_TEMPLATE = "template";
    static final String KEY_BODY = "body";
    static final String KEY_ELEMENTS = "elements";
    static final String KEY_TAG = "tag";
    static final String KEY_CONTENT = "content";
    static final String KEY_ELEMENT_ID = "element_id";
    static final String KEY_NAME = "name";
    static final String KEY_REQUIRED = "required";
    static final String KEY_WIDTH = "width";
    static final String KEY_PLACEHOLDER = "placeholder";
    static final String KEY_TEXT = "text";
    static final String KEY_TYPE = "type";
    static final String KEY_SIZE = "size";
    static final String KEY_DIRECTION = "direction";
    static final String KEY_FORM_ACTION_TYPE = "form_action_type";
    static final String KEY_BEHAVIORS = "behaviors";
    static final String KEY_VALUE = "value";
    static final String KEY_COLUMNS = "columns";
    static final String KEY_WEIGHT = "weight";
    static final String KEY_OPTIONS = "options";
    static final String KEY_DATA = "data";
    static final String KEY_CARD_ID = "card_id";

    // 组件标签
    static final String TAG_MARKDOWN = "markdown";
    static final String TAG_PLAIN_TEXT = "plain_text";
    static final String TAG_HR = "hr";
    static final String TAG_BUTTON = "button";
    static final String TAG_FORM = "form";
    static final String TAG_INPUT = "input";
    static final String TAG_DATE_PICKER = "date_picker";
    static final String TAG_SELECT_STATIC = "select_static";
    static final String TAG_MULTI_SELECT_STATIC = "multi_select_static";
    static final String TAG_COLUMN_SET = "column_set";
    static final String TAG_COLUMN = "column";

    // 属性常量
    static final String BUTTON_TYPE_PRIMARY = "primary";
    static final String BUTTON_TYPE_DANGER = "danger";
    static final String BUTTON_TYPE_DEFAULT = "default";
    static final String SIZE_SMALL = "small";
    static final String WIDTH_FILL = "fill";
    static final String WIDTH_WEIGHTED = "weighted";
    static final String DIRECTION_VERTICAL = "vertical";
    static final String BEHAVIOR_CALLBACK = "callback";
    static final String FORM_ACTION_SUBMIT = "submit";
    static final String CONTENT_TYPE_CARD = "card";

    private FeishuCardSchema() {
    }

    static Map<String, Object> buildCard(String title, String template, List<Map<String, Object>> elements) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put(KEY_SCHEMA, SCHEMA_VERSION);
        card.put(KEY_HEADER, Map.of(
                KEY_TITLE, plainText(title),
                KEY_TEMPLATE, template));
        card.put(KEY_BODY, Map.of(KEY_ELEMENTS, elements));
        return card;
    }

    static Map<String, Object> plainText(String content) {
        return Map.of(KEY_TAG, TAG_PLAIN_TEXT, KEY_CONTENT, content);
    }

    static Map<String, Object> markdownElement(String content) {
        return Map.of(KEY_TAG, TAG_MARKDOWN, KEY_CONTENT, content);
    }

    static Map<String, Object> hrElement() {
        return Map.of(KEY_TAG, TAG_HR);
    }

    static List<Map<String, Object>> callbackBehaviors(Map<String, Object> value) {
        return List.of(Map.of(KEY_TYPE, BEHAVIOR_CALLBACK, KEY_VALUE, value));
    }

    static Map<String, Object> formContainer(String formName, List<Map<String, Object>> elements) {
        return Map.of(
                KEY_TAG, TAG_FORM,
                KEY_NAME, formName,
                KEY_DIRECTION, DIRECTION_VERTICAL,
                KEY_ELEMENTS, elements);
    }
}
