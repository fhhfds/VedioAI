<template>
  <section class="page" aria-labelledby="forbidden-heading">
    <header class="page-header">
      <h1 id="forbidden-heading">无权访问</h1>
    </header>
    <div>
      <RouterLink class="primary" :to="{ name: 'media' }">返回素材库</RouterLink>
    </div>
  </section>
</template>