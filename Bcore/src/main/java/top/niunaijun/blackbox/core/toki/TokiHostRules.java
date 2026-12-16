package top.niunaijun.blackbox.core.toki;

/**
 * Host-symbol behavioral rules (method-v1 format), adapted from
 * Toki's toki-host-rules.tsv (MeiYongAI/Toki, MIT License,
 * Copyright (c) 2026 MeiYongAI). Subset covering phase-2 symbols.
 * Columns: symbol, method-v1, signature, anchors, role.
 */
final class TokiHostRules {
    static final String[] RULES = {
            "COLD_FEED\tmethod-v1\t()Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;\tstatic|string:filterCacheByUid skip filter, exist empty uid|call:Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;->getItems()Ljava/util/List;\tread",
            "PRELOADED_FEED\tmethod-v1\t()Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;\tstring:feed_response_from_nuj_preload|string:full_feed_thread_switch_cost_2\tread",
            "OFFLINE_RECOVERY\tmethod-v1\t()Z\tstatic|field:Lcom/ss/android/ugc/aweme/offlinemode/experiment/OfflineFypRecoveryConfig;->enabled:Z\tenabled",
            "FEED_ADAPTER\tmethod-v1\t(IILjava/util/List;)V\tinvoke:INVOKE_SUPER:Landroidx/viewpager/widget/PagerAdapter;->notifyDataSetChanged()V|call:Lcom/ss/android/ugc/aweme/feed/model/Aweme;->getAid()Ljava/lang/String;|call:Lcom/bytedance/mt/protector/impl/collections/ListProtector;->add(Ljava/util/List;ILjava/lang/Object;)V\tbatch",
            "FEED_ADAPTER\tmethod-v1\t(ILcom/ss/android/ugc/aweme/feed/model/Aweme;)V\tstring:position out of range|invoke:INVOKE_SUPER:Landroidx/viewpager/widget/PagerAdapter;->notifyDataSetChanged()V\tinsert",
            "FEED_ADAPTER\tmethod-v1\t(ILcom/ss/android/ugc/aweme/feed/model/Aweme;)V\tcall:Landroid/text/TextUtils;->equals(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Z|invoke:INVOKE_SUPER:Landroidx/viewpager/widget/PagerAdapter;->notifyDataSetChanged()V\treplace",
            "FEED_ADAPTER\tmethod-v1\t(ILcom/ss/android/ugc/aweme/feed/model/Aweme;)V\tcall:Landroid/text/TextUtils;->equals(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Z|invoke:INVOKE_VIRTUAL:self:(ILcom/ss/android/ugc/aweme/feed/model/Aweme;)V\tremoveInsert",
            "FEED_ADAPTER\tmethod-v1\t(ILcom/ss/android/ugc/aweme/feed/model/Aweme;)V\tcalled-by:removeInsert|invoke:INVOKE_VIRTUAL:obfuscated:(I)Lcom/ss/android/ugc/aweme/feed/model/Aweme;\tremove",
            "FEED_ADAPTER\tmethod-v1\t()Ljava/util/List;\tcalled-by:batch|invoke:INVOKE_VIRTUAL:obfuscated:()Ljava/util/List;\tgetData",
            "RECOMMEND_ADAPTER\tmethod-v1\t(IILjava/util/List;)V\tinvoke:INVOKE_INTERFACE:obfuscated:(ILjava/util/List;)V|invoke:INVOKE_VIRTUAL:Landroidx/viewpager/widget/PagerAdapter;->notifyDataSetChanged()V|call:Ljava/util/List;->isEmpty()Z\tbatch",
            "RECOMMEND_MODEL\tmethod-v1\t(IILjava/util/List;)Ljava/util/List;\tinvoke:INVOKE_INTERFACE:obfuscated:(IILjava/util/List;)Ljava/util/List;|invoke:INVOKE_STATIC:obfuscated:(Ljava/lang/Iterable;)Ljava/util/List;\tbatch",
            "RECOMMEND_MODEL\tmethod-v1\t(Ljava/util/List;Z)V\tinvoke:INVOKE_INTERFACE:obfuscated:(Ljava/util/List;)V|invoke:INVOKE_INTERFACE:obfuscated:()I|invoke:INVOKE_STATIC:obfuscated:(Ljava/lang/Iterable;)Ljava/util/List;\tupdate",
            "RECOMMEND_MODEL\tmethod-v1\t(Ljava/util/List;)V\tinvoke:INVOKE_INTERFACE:obfuscated:(Ljava/util/List;)V|invoke:INVOKE_INTERFACE:obfuscated:()I|invoke:INVOKE_STATIC:obfuscated:(Ljava/lang/Iterable;)Ljava/util/List;\tappend",
            "AUTHOR_LOCATION\tmethod-v1\t(Ljava/lang/String;Lcom/ss/android/ugc/aweme/profile/model/User;Lcom/ss/android/ugc/aweme/feed/model/Aweme;)Ljava/lang/String;\tstatic|call:Lcom/ss/android/ugc/aweme/feed/model/Aweme;->getAuthor()Lcom/ss/android/ugc/aweme/profile/model/User;|call:Lcom/ss/android/ugc/aweme/profile/model/User;->getNickname()Ljava/lang/String;|call:Lcom/ss/android/ugc/aweme/profile/model/User;->isAdFake()Z|call:Lcom/ss/android/ugc/aweme/feed/model/AwemeRawAd;->getOmVast()Lcom/ss/android/ugc/aweme/commercialize/model/OmVast;\tbuild",
            "SETTINGS\tmethod-v1\t(IILjava/lang/String;Z)I\tcall:Ljava/lang/Integer;->intValue()I|invoke:INVOKE_VIRTUAL:self:(IIILjava/lang/String;Z)I\treadInt",
            "SEARCH_AUTO_SCROLL\tmethod-v1\t()Z\tstring:search_auto_scroll|invoke:INVOKE_VIRTUAL:obfuscated:(Ljava/lang/String;IZ)I\tgate",
            "AUTO_SCROLL_MENU\tmethod-v1\t(LX/*;)LX/*;\tstring:not create auto scroll item, enterFrom:|string:createAutoScrollItem, add auto scroll item to the menu|call:Lcom/ss/android/ugc/aweme/feed/model/AwemeExtKt;->isAdTraffic(Lcom/ss/android/ugc/aweme/feed/model/Aweme;)Z\tbuild",
            "AUTO_SCROLL_PLAYBACK\tmethod-v1\t(Z)Z\tcall:Lcom/ss/android/ugc/aweme/feed/model/AwemeExtKt;->isAdTraffic(Lcom/ss/android/ugc/aweme/feed/model/Aweme;)Z|call:Lcom/ss/android/ugc/aweme/feed/model/AwemeRawAd;->getShowMaskTimes()I\tcanAdvance",
            "LAYOUT_TOP_TABS\tmethod-v1\t(Landroid/view/View;LX/*;)LX/*;\tcall:Landroid/view/View;->setFocusable(Z)V|call:Landroid/view/View;->setMinimumWidth(I)V|invoke:INVOKE_INTERFACE:obfuscated:()Ljava/lang/String;\tbind",
            "LAYOUT_BOTTOM_ITEM\tmethod-v1\t()Lcom/bytedance/tux/input/TuxTextView;\tname:getTabTitleView\tview",
            "BACKGROUND_AUDIO\tmethod-v1\t()Ljava/lang/Object;\tstring:background_play_enable\tgroup",
    };

    private TokiHostRules() {
    }
}
