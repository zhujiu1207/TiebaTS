//
// 通用日志宏(纯宏头文件, 无符号链接依赖)。
// tag 统一为 "TiebaTS", logcat 过滤规则按旧 tag 配置的需同步调整;
// 级别语义: LOGI/LOGW/LOGE 按 ANDROID_LOG_INFO/WARN/ERROR 原样映射,
// 不做跨级别折叠(logcat 按级别过滤时 INFO 线索不与真错误混淆)。
//

#ifndef TS_LOG_H
#define TS_LOG_H

#include <android/log.h>

#ifndef TS_LOG_TAG
#define TS_LOG_TAG "TiebaTS"
#endif

#define TS_LOGI(...) ((void)__android_log_print(ANDROID_LOG_INFO, TS_LOG_TAG, __VA_ARGS__))
#define TS_LOGW(...) ((void)__android_log_print(ANDROID_LOG_WARN, TS_LOG_TAG, __VA_ARGS__))
#define TS_LOGE(...) ((void)__android_log_print(ANDROID_LOG_ERROR, TS_LOG_TAG, __VA_ARGS__))

#endif //TS_LOG_H
