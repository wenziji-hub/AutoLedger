package com.moneyremember.engine.rules

import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.TransactionType

object AutoCategorizer {

    val DEFAULT_EXPENSE_CATEGORIES = listOf(
        "餐饮美食", "交通出行", "购物消费", "生活日用",
        "休闲娱乐", "医疗健康", "居住房租", "教育学习",
        "人情往来", "通讯缴费", "其他支出"
    )

    val DEFAULT_INCOME_CATEGORIES = listOf(
        "工资薪金", "理财收益", "收款转账", "退款返现", "兼职副业", "其他收入"
    )

    val DEFAULT_TRANSFER_CATEGORIES = listOf("内部转账", "信用还款")

    private val builtInRules: List<CategoryRule> = listOf(
        // 餐饮美食
        CategoryRule("外卖", "餐饮美食", TransactionType.EXPENSE, 20),
        CategoryRule("美团外卖", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("饿了么", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("瑞幸", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("星巴克", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("霸王茶姬", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("喜茶", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("奈雪", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("蜜雪冰城", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("库迪", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("肯德基", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("麦当劳", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("汉堡王", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("海底捞", "餐饮美食", TransactionType.EXPENSE, 25),
        CategoryRule("咖啡", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("奶茶", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("食堂", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("餐饮", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("餐厅", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("饭店", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("面馆", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("火锅", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("烧烤", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("早餐", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("小吃", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("烘焙", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("面包", "餐饮美食", TransactionType.EXPENSE, 15),
        CategoryRule("水果", "餐饮美食", TransactionType.EXPENSE, 15),

        // 交通出行
        CategoryRule("滴滴", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("高德打车", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("曹操出行", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("T3出行", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("哈啰", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("青桔", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("乘车码", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("地铁", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("公交", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("12306", "交通出行", TransactionType.EXPENSE, 25),
        CategoryRule("铁路", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("航空", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("机票", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("出行", "交通出行", TransactionType.EXPENSE, 15),
        CategoryRule("加油", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("中石化", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("中石油", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("停车", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("ETC", "交通出行", TransactionType.EXPENSE, 20),
        CategoryRule("充电桩", "交通出行", TransactionType.EXPENSE, 20),

        // 购物消费
        CategoryRule("淘宝", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("天猫", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("京东", "购物消费", TransactionType.EXPENSE, 18),
        CategoryRule("拼多多", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("抖音商城", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("得物", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("唯品会", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("山姆", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("盒马", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("永辉", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("沃尔玛", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("大润发", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("优衣库", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("名创优品", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("Apple", "购物消费", TransactionType.EXPENSE, 20),
        CategoryRule("苹果", "购物消费", TransactionType.EXPENSE, 18),

        // 生活日用
        CategoryRule("便利店", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("全家", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("罗森", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("7-11", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("美宜佳", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("超市", "生活日用", TransactionType.EXPENSE, 15),
        CategoryRule("顺丰", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("快递", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("菜鸟", "生活日用", TransactionType.EXPENSE, 20),
        CategoryRule("理发", "生活日用", TransactionType.EXPENSE, 20),

        // 通讯缴费
        CategoryRule("中国移动", "通讯缴费", TransactionType.EXPENSE, 25),
        CategoryRule("中国联通", "通讯缴费", TransactionType.EXPENSE, 25),
        CategoryRule("中国电信", "通讯缴费", TransactionType.EXPENSE, 25),
        CategoryRule("话费", "通讯缴费", TransactionType.EXPENSE, 22),
        CategoryRule("宽带", "通讯缴费", TransactionType.EXPENSE, 22),
        CategoryRule("电费", "通讯缴费", TransactionType.EXPENSE, 22),
        CategoryRule("水费", "通讯缴费", TransactionType.EXPENSE, 22),
        CategoryRule("燃气", "通讯缴费", TransactionType.EXPENSE, 22),
        CategoryRule("国家电网", "通讯缴费", TransactionType.EXPENSE, 25),

        // 休闲娱乐
        CategoryRule("Steam", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("腾讯视频", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("爱奇艺", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("优酷", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("哔哩哔哩", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("B站", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("网易云", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("QQ音乐", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("猫眼", "休闲娱乐", TransactionType.EXPENSE, 25),
        CategoryRule("电影", "休闲娱乐", TransactionType.EXPENSE, 20),
        CategoryRule("酒店", "休闲娱乐", TransactionType.EXPENSE, 20),
        CategoryRule("携程", "休闲娱乐", TransactionType.EXPENSE, 20),
        CategoryRule("飞猪", "休闲娱乐", TransactionType.EXPENSE, 20),
        CategoryRule("游戏", "休闲娱乐", TransactionType.EXPENSE, 18),
        CategoryRule("会员", "休闲娱乐", TransactionType.EXPENSE, 12),

        // 医疗健康
        CategoryRule("医院", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("药房", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("药店", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("诊所", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("体检", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("口腔", "医疗健康", TransactionType.EXPENSE, 25),
        CategoryRule("买药", "医疗健康", TransactionType.EXPENSE, 25),

        // 居住房租
        CategoryRule("房租", "居住房租", TransactionType.EXPENSE, 25),
        CategoryRule("自如", "居住房租", TransactionType.EXPENSE, 25),
        CategoryRule("物业", "居住房租", TransactionType.EXPENSE, 22),
        CategoryRule("房贷", "居住房租", TransactionType.EXPENSE, 25),
        CategoryRule("宜家", "居住房租", TransactionType.EXPENSE, 20),

        // 教育学习
        CategoryRule("书店", "教育学习", TransactionType.EXPENSE, 20),
        CategoryRule("课程", "教育学习", TransactionType.EXPENSE, 20),
        CategoryRule("培训", "教育学习", TransactionType.EXPENSE, 20),
        CategoryRule("学费", "教育学习", TransactionType.EXPENSE, 20),
        CategoryRule("考试", "教育学习", TransactionType.EXPENSE, 20),

        // 人情往来
        CategoryRule("红包", "人情往来", TransactionType.EXPENSE, 18),
        CategoryRule("转账", "人情往来", TransactionType.EXPENSE, 10),
        CategoryRule("亲属卡", "人情往来", TransactionType.EXPENSE, 18),

        // 收入规则
        CategoryRule("工资", "工资薪金", TransactionType.INCOME, 30),
        CategoryRule("代发", "工资薪金", TransactionType.INCOME, 25),
        CategoryRule("薪资", "工资薪金", TransactionType.INCOME, 30),
        CategoryRule("奖金", "工资薪金", TransactionType.INCOME, 25),
        CategoryRule("余额宝", "理财收益", TransactionType.INCOME, 25),
        CategoryRule("零钱通", "理财收益", TransactionType.INCOME, 25),
        CategoryRule("收益", "理财收益", TransactionType.INCOME, 22),
        CategoryRule("利息", "理财收益", TransactionType.INCOME, 22),
        CategoryRule("分红", "理财收益", TransactionType.INCOME, 22),
        CategoryRule("红包", "收款转账", TransactionType.INCOME, 15),
        CategoryRule("收款", "收款转账", TransactionType.INCOME, 12),
        CategoryRule("转账", "收款转账", TransactionType.INCOME, 12)
    )

    fun categorize(
        transaction: ParsedTransaction,
        customRules: List<CategoryRule> = emptyList()
    ): String {
        if (transaction.type == TransactionType.TRANSFER) {
            return if (transaction.merchant.contains("还款") || transaction.rawSummary.contains("还款")) {
                "信用还款"
            } else {
                "内部转账"
            }
        }
        if (transaction.type == TransactionType.REFUND) {
            return "退款返现"
        }

        val haystack = "${transaction.merchant} ${transaction.note} ${transaction.rawSummary}".lowercase()

        // 1. User-defined custom rules always win (sorted by priority descending)
        val matchedCustom = customRules
            .filter { it.keyword.isNotBlank() && (it.type == null || it.type == transaction.type) }
            .sortedByDescending { it.priority }
            .firstOrNull { haystack.contains(it.keyword.trim().lowercase()) }
        if (matchedCustom != null) {
            return matchedCustom.category
        }

        // 2. Built-in Chinese merchant rules
        val matchedBuiltIn = builtInRules
            .filter { it.type == null || it.type == transaction.type }
            .sortedByDescending { it.priority }
            .firstOrNull { haystack.contains(it.keyword.lowercase()) }
        if (matchedBuiltIn != null) {
            return matchedBuiltIn.category
        }

        return when (transaction.type) {
            TransactionType.EXPENSE -> "其他支出"
            TransactionType.INCOME -> "其他收入"
            TransactionType.TRANSFER -> "内部转账"
            TransactionType.REFUND -> "退款返现"
        }
    }
}
