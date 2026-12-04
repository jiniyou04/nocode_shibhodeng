# 막차신호등 버스 API 프록시 (Vercel)

앱이 서울시 버스도착정보 API를 직접 부르면 서비스키가 APK 안에 들어간다. 그래서 앱은 이 함수를 부르고,
이 함수가 Vercel에 저장된 키를 붙여 대신 부른다.

```
앱 ──(키 없음, https)──▶ /api/bus?op=… ──(키 붙임)──▶ ws.bus.go.kr
```

- 함수: `api/bus.js` (Node.js, 서울 리전 `icn1`)
- 키: Vercel 환경변수 `SEOUL_BUS_API_KEY` (Production)
- 앱 쪽 주소: `app/build.gradle.kts`의 `BUS_PROXY_URL` (local.properties에서 바꿀 수 있음)

## 배포 / 키 바꾸기

```bash
cd bus-proxy
vercel login                                   # 처음 한 번
vercel deploy --prod                           # 배포
vercel env add SEOUL_BUS_API_KEY production    # 키 넣기 (바꿀 땐 vercel env rm 후 다시 add, 그리고 재배포)
```

## 확인

```bash
curl "https://<배포 주소>/api/bus?op=getArrInfoByRouteAll&busRouteId=100100079"
```
