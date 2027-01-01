function applyFirstFloor(titleScale, bodyScale, hideBar) {
    if (location.hostname !== 'tieba.baidu.com' ||
        !['/mo/q/hybrid-main-pb/pb', '/mo/q/hybrid-main-pb/pb/hybrid'].includes(location.pathname.replace(/[/]$/, ''))) return;

    // 同一预加载页面可能再次收到完成回调。测量宿主原始字号前先撤下上一轮样式。
    if (typeof window.__tsFirstFloor === 'function') window.__tsFirstFloor();
    if (titleScale === 100 && bodyScale === 100 && !hideBar) return;
    const style = document.createElement('style');
    document.head.appendChild(style);
    const root = '.pb-page-container ';
    const title = root + '.pb-title-wrap';
    const body = root + '.pb-content-wrap';
    const bar = root + '.share-agree-card';
    const hideRule = hideBar ? bar + '{display:none!important}' : '';
    style.textContent = hideRule;
    let frame = 0;
    let lastHeading;
    let lastContent;
    let measureAgain = true;

    function fontRule(element, selector, scale) {
        if (!element || scale === 100) return '';
        const base = getComputedStyle(element);
        const size = parseFloat(base.fontSize) * scale / 100;
        const line = parseFloat(base.lineHeight) * scale / 100;
        if (!(size > 0)) return '';
        return selector + '{font-size:' + size + 'px!important;line-height:' +
            (line > 0 ? line + 'px' : 'normal') + '!important}';
    }

    function apply() {
        frame = 0;
        const heading = document.querySelector(title + ' .pb-title');
        const content = document.querySelector(body);
        if (!measureAgain && heading === lastHeading && content === lastContent) return;
        // 先撤掉本模块的字号，避免只替换正文时标题被重复缩放。
        style.disabled = true;
        try {
            const titleRule = fontRule(heading, title + ',' + title + ' .pb-title', titleScale);
            const bodyRule = fontRule(content, body, bodyScale);
            const rules = titleRule + bodyRule + hideRule;
            if (style.textContent !== rules) style.textContent = rules;
            lastHeading = heading;
            lastContent = content;
            measureAgain = false;
        } finally {
            style.disabled = false;
        }
    }

    function schedule() {
        if (!frame) frame = requestAnimationFrame(apply);
    }

    function remeasure() {
        measureAgain = true;
        schedule();
    }

    // Vue 复用节点时，字号可能来自节点或祖先的新样式。忽略无关动画和 head 中自身的 CSS。
    const observer = new MutationObserver(records => {
        for (const record of records) {
            const target = record.target;
            if (record.type === 'childList') {
                schedule();
            } else if (target.contains(lastHeading) || target.contains(lastContent) ||
                       target.matches('.pb-page-container,.pb-title-wrap,.pb-title,.pb-content-wrap')) {
                remeasure();
                break;
            }
        }
    });
    // 预加载先返回空页面，Vue 稍后挂载首楼。单独隐藏互动栏只需 CSS。
    if (titleScale !== 100 || bodyScale !== 100) {
        const attributes = { attributes: true, attributeFilter: ['style', 'class'] };
        observer.observe(document.documentElement, attributes);
        observer.observe(document.body, { ...attributes, childList: true, subtree: true });
        window.addEventListener('resize', remeasure);
        apply();
    }
    window.__tsFirstFloor = () => {
        observer.disconnect();
        window.removeEventListener('resize', remeasure);
        cancelAnimationFrame(frame);
        style.remove();
        delete window.__tsFirstFloor;
    };
}
