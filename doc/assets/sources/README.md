# 공개 그림을 고르는 기준

간단한 흐름은 [프로젝트 소개](../../../README.md), [업무 경계](../../design/02-domain-design.md), [단계 비교](../../design/05-architecture.md)의 Mermaid를 직접 수정한다. [인원과 장수](../../design/01-business-flow.md), [루트별 책임](../../design/03-domain-model.md)은 Markdown 표에서 관리한다. 별도 이미지 파일을 만들지 않는다.

## 장애 복구 그림만 캡처하는 이유

[결제 응답 유실](../../design/04-consistency.md)은 세 가지 전송 근거와 기한·자원 처리의 차이를 같은 행에서 비교해야 한다. [편집 원본](uncertainty.svg)을 고치고 브라우저의 HTML에 표시된 그림만 [공개 PNG](../images/uncertainty.png)로 저장한다. 로컬 장애 실습에서도 같은 원본을 쓴다.

1. 원문과 그림에서 미전송·전송 여부 불명·전송 후 응답 유실의 조건과 결과를 대조한다.
2. 저장소 루트에서 한글 글꼴을 사용할 수 있는 Chromium과 Playwright로 아래 예제를 실행한다. 960 CSS 픽셀, 배율 2로 캡처한다.
3. 약 800px 너비와 모바일에서 문구·선·잘림을 확인하고 Markdown 대체 텍스트를 맞춘다. 공개 문서에서 로컬 학습실 경로를 참조하지 않는다.

```js
const { chromium } = require('playwright')
const { readFileSync } = require('node:fs')

async function capture() {
  const browser = await chromium.launch()
  try {
    const page = await browser.newPage({
      viewport: { width: 960, height: 800 }, deviceScaleFactor: 2
    })
    const src = 'data:image/svg+xml;base64,' + readFileSync('doc/assets/sources/uncertainty.svg').toString('base64')
    await page.setContent('<body style="margin:0"><img width="960" src="' + src + '"></body>')
    await page.locator('img').evaluate(img => img.decode())
    await page.locator('img').screenshot({ path: 'doc/assets/images/uncertainty.png' })
  } finally {
    await browser.close()
  }
}
capture()
```
