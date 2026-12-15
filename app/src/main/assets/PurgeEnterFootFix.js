            (function(){
              if(window.__tsFootFix){return true;}
              window.__tsFootFix=true;
              function readCacheList(){
                try{
                  var raw=window.localStorage.getItem('forumTab.forumData');
                  if(!raw){return null;}
                  var o=JSON.parse(raw);
                  var h=o&&o.historyForumServer;
                  return (h&&h.length)?h:null;
                }catch(e){return null;}
              }
              function readBackup(){
                try{
                  var raw=window.localStorage.getItem('__tsFootBackup');
                  if(!raw){return null;}
                  var a=JSON.parse(raw);
                  return (a&&a.length)?a:null;
                }catch(e){return null;}
              }
              function writeBackup(a){
                try{if(a&&a.length){window.localStorage.setItem('__tsFootBackup',JSON.stringify(a));}}catch(e){}
              }
              function seedList(){return readCacheList()||readBackup();}
              try{
                var c=readCacheList();
                if(footSwitchOn()&&c){writeBackup(c);}
                var oS=window.localStorage.setItem.bind(window.localStorage);
                window.localStorage.setItem=function(k,v){
                  try{
                    if(footSwitchOn()&&String(k)==='forumTab.forumData'&&v){
                      var o=JSON.parse(v);
                      var h=(o&&o.historyForumServer)||[];
                      if(h.length){writeBackup(h);}
                      else{
                        var b=readBackup();
                        if(b){o.historyForumServer=b;v=JSON.stringify(o);}
                      }
                    }
                  }catch(e){}
                  return oS(k,v);
                };
              }catch(e){}
              function fixBody(b){
                try{
                  if(footSwitchOn()&&String(b).indexOf('history=%5B%5D')>=0){
                    var src=seedList();
                    if(src){
                      var list=[];
                      for(var i=0;i<src.length;i++){
                        list.push({forum_id:String(src[i].forum_id),visit_time:String(src[i].visit_time)});
                      }
                      return String(b).split('history=%5B%5D').join('history='+encodeURIComponent(JSON.stringify(list)));
                    }
                  }
                }catch(e){}
                return b;
              }
              try{
                var oOpen=XMLHttpRequest.prototype.open,oSend=XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open=function(m,u){this.__tsFootUrl=String(u);return oOpen.apply(this,arguments);};
                XMLHttpRequest.prototype.send=function(b){
                  try{
                    if(this.__tsFootUrl&&this.__tsFootUrl.indexOf('gethistoryforum')>=0&&b!=null){
                      var nb=fixBody(String(b));
                      if(nb!==b){return oSend.call(this,nb);}
                    }
                  }catch(e){}
                  return oSend.apply(this,arguments);
                };
              }catch(e){}
              // ===== 首屏足迹补偿(2026-12-06) =====
              // 竞速根因: H5 在组件 setup 时立即发起首次足迹拉取(N=w(+footStatusSwitch)
              // → system.getHistoryForumData → gethistoryforum XHR), 早于本脚本的
              // 注入首拍(onPrimary 后 100ms; WebView 加载快时页面 setup 先完成),
              // 首次请求带空 history 出去 → 首屏无足迹; 之后任意一次重拉时拦截
              // 已就位才命中 → 真机表现为"刷新才显示"。隐藏首页下首拉为空有两层
              // 来源(原生 JSAPI 读不到 + 冷启直落进吧时 jd9 足迹 DB 异步加载未
              // 完成), 两者都随"延后重拉"自愈, 故不重建首拉, 而是补发一次重拉。
              // 派发通道镜像宿主 native→H5 中继(so8.c 原样: Event('naNotify')+
              // detail 赋值+document.dispatchEvent): base.umd 生命周期实例监听
              // naNotify 中继给 main-page 的 notify 处理器, key=forumTab.didAppear
              // 且 isUserClick 非 1 时精确只做足迹重拉(w), 无列表刷新副作用;
              // 监听器未就位时事件进 _fePendingList、startListen 时冲刷, 无丢失窗口。
              // 3 次退避补发(1.2s/2.5s/4s), 足迹块渲染出即停; footStatusSwitch
              // 关闭(用户在宿主侧设置里关"我的足迹")时不补发。开关读 base.umd
              // 的 init data 缓存(__tb_data__.initData.bizData, main-page setup
              // 时已写入), 读不到按在位处理(派发本身对关态无副作用, w(0) 只清空)。
              function footSwitchOn(){
                try{
                  var d=(window.__tb_data__&&window.__tb_data__.initData)||{};
                  var v=(d.bizData||{}).footStatusSwitch;
                  if(v===undefined||v===null||v===''){return true;}
                  return +v===1;
                }catch(e){return true;}
              }
              function footRendered(){
                try{return !!document.querySelector('.foot-print-wrapper');}catch(e){return true;}
              }
              function scheduleFootRepull(){
                if(window.__tsFootRepull){return;}
                window.__tsFootRepull=true;
                var attempts=0;
                var timer=null;
                function tick(){
                  timer=null;
                  attempts++;
                  if(footRendered()){return;}
                  if(footSwitchOn()){
                    try{
                      var ev=new Event('naNotify');
                      ev.detail={key:'forumTab.didAppear',data:{isUserClick:'0'}};
                      document.dispatchEvent(ev);
                    }catch(e){}
                  }
                  if(attempts<3){timer=setTimeout(tick,attempts===1?2500:4000);}
                }
                timer=setTimeout(tick,1200);
              }
              try{scheduleFootRepull();}catch(e){}
              return false;
            })();
