            (function(){
              // 双tab页 H5 兜底(2026-12-02 方案A; 2026-12-05 收窄)。
              // 双tab页("我的吧/吧广场")主来源是宿主 schema 重写器把进吧 URL
              // 追加 /hybrid 段(详见 PurgeEnter.kt 双tab根治注释)——该形态已由
              // Java 层 TbWebView.loadUrl before 钩点根治, 本脚本不再处理
              // (H5 replace 回 mainPage 会再次过宿主 loadUrl 被追加回去,
              // 死循环, 真机实证)。本脚本保留唯一兜底: 云端 forum_entry 通道
              // 直接下发 forumConcern 双tab页(SP forum_entry_url_sp_key,
              // 模拟器改 SP 实证的形态)——该 URL 原样进 loadUrl 不被重写器
              // 追加(路径已是 /forumConcern 非白名单模块根), 只能 H5 层换回。
              // replace 不产生返回栈条目, 用户按返回仍是退出进吧, 行为自然。
              // 幂等: 标记防重复 replace(replace 触发的同 URL 重载会重新执行
              // 本脚本, 无标记会循环); mainPage 上本脚本短路返回(路径不符)。
              try{
                if(window.__tsForumFix){return false;}
                var p=window.location.pathname||'';
                if(p.indexOf('/mo/q/hybrid-main-bawu/forumConcern')<0){return false;}
                window.__tsForumFix=true;
                window.location.replace(
                  'https://tieba.baidu.com/mo/q/hybrid-main-forumtab/mainPage?nonavigationbar=1&customfullscreen=1&user_skin_overlay=0&loadingSignal=1'
                );
                return 'REPLACED';
              }catch(e){}
              return false;
            })();
