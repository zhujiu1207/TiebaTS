package gm.tieba.tabswitch.hooker.auto

import java.util.Calendar

// 签到类功能统一的高峰期闸门: 0:00-1:00 为贴吧高峰期, 服务端不允许签到,
// 自动签到与自动打开签到界面在此时段一律跳过。
// 跳过时不写任何"当日已做"标记(putSignDate/putOpenSignDate)与限次计数,
// 1 点后的下次冷启动/页面重建自然补上, 与"当日首次"既有语义无缝衔接。
// hour 参数注入便于 JVM 单测; 默认取当前时刻。
internal fun isPeakHourBlocked(calendar: Calendar = Calendar.getInstance()): Boolean {
    return calendar[Calendar.HOUR_OF_DAY] < 1
}
