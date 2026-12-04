<template>
  <div class="auth-layout">
    <aside class="auth-brand">
      <RouterLink class="auth-wordmark" :to="{ name: 'media' }">
        <span class="auth-brand-mark" aria-hidden="true">
          <svg width="16" height="16" viewBox="0 0 20 20" fill="none">
            <rect x="2.2" y="3.5" width="15.6" height="13" rx="2.4" stroke="currentColor" stroke-width="1.6" />
            <path d="M8.5 7.2L13.2 10L8.5 12.8V7.2Z" fill="#e8a03e" />
          </svg>
        </span>
        VedioAI
      </RouterLink>

      <div class="auth-brand-content">
        <p class="auth-brand-title">视频创作<br>工作台</p>
        <p class="auth-brand-caption">一次上传，在同一份素材上完成分析、高光和解说。</p>
        <div class="auth-reel" aria-hidden="true">
          <div class="auth-reel-ruler"><span>00:00</span><span>00:15</span><span>00:30</span><span>00:45</span></div>
          <div class="auth-reel-lane"><span></span><span></span><span></span></div>
          <div class="auth-reel-lane"><span></span><span></span></div>
          <div class="auth-reel-lane"><span></span><span></span><span></span></div>
          <i class="auth-reel-playhead"></i>
        </div>
      </div>
    </aside>

    <main class="auth-main">
      <RouterLink class="auth-wordmark auth-wordmark-mobile" :to="{ name: 'media' }">
        <span class="auth-brand-mark" aria-hidden="true">
          <svg width="16" height="16" viewBox="0 0 20 20" fill="none">
            <rect x="2.2" y="3.5" width="15.6" height="13" rx="2.4" stroke="currentColor" stroke-width="1.6" />
            <path d="M8.5 7.2L13.2 10L8.5 12.8V7.2Z" fill="#e8a03e" />
          </svg>
        </span>
        VedioAI
      </RouterLink>
      <section class="auth-panel" aria-labelledby="auth-heading">
        <RouterView />
      </section>
      <RouterLink class="auth-return" :to="{ name: 'media' }">返回素材库</RouterLink>
    </main>
  </div>
</template>
