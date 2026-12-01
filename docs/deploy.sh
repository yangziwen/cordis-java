#!/usr/bin/env sh

set -e

# 构建静态站点（课程正文就在 docs/docs/course 里维护，不再从别处同步）
npm run docs:build

cd docs/.vuepress/dist

git init
git add -A
git commit -m 'deploy'

git push -f git@github.com:yangziwen/cordis-java.git main:gh-pages

cd -
