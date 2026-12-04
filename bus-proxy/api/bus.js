/**
 * 막차신호등 앱 대신 서울시 버스도착정보 API를 불러 주는 함수.
 *
 * 서비스키는 Vercel 환경변수 SEOUL_BUS_API_KEY 에만 둔다. 앱(APK)에는 이 함수의 주소만 들어가므로
 * APK를 풀어 봐도 키가 나오지 않는다.
 *
 *   GET /api/bus?op=getArrInfoByRoute&stId=…&busRouteId=…&ord=…   정류장 하나의 실시간 도착
 *   GET /api/bus?op=getArrInfoByRouteAll&busRouteId=…              노선 전체 정류장의 막차 시각
 */

// 이 서버는 https 연결을 받지 않아 http로 부른다. 앱 ↔ 이 함수 구간은 https다.
const UPSTREAM = "http://ws.bus.go.kr/api/rest/arrive/";

// 앱이 쓰는 두 기능만 통과시킨다. 같은 요청이 몰려도 API 하루 호출 한도를 덜 쓰도록 CDN에 잠깐 캐시한다.
// 실시간 도착은 금방 바뀌므로 15초, 정류장 막차 시각은 하루 동안 거의 그대로라 10분.
const OPERATIONS = {
  getArrInfoByRoute: { params: ["stId", "busRouteId", "ord"], cacheSeconds: 15 },
  getArrInfoByRouteAll: { params: ["busRouteId"], cacheSeconds: 600 },
};

export async function GET(request) {
  const input = new URL(request.url).searchParams;
  const op = input.get("op") ?? "";
  const spec = Object.hasOwn(OPERATIONS, op) ? OPERATIONS[op] : null;
  if (!spec) return fail(404, "지원하지 않는 요청이에요.");

  const key = process.env.SEOUL_BUS_API_KEY?.trim();
  if (!key) return fail(500, "서버에 SEOUL_BUS_API_KEY가 설정되지 않았어요.");

  // 정류장·노선 번호는 숫자뿐이다. 다른 값은 그대로 넘기지 않는다.
  const query = new URLSearchParams();
  for (const name of spec.params) {
    const value = input.get(name) ?? "";
    if (!/^\d{1,12}$/.test(value)) return fail(400, `${name} 값이 올바르지 않아요.`);
    query.set(name, value);
  }
  query.set("resultType", "json");
  // 공공데이터포털의 'Encoding' 키는 그대로, 'Decoding' 키는 인코딩해서 붙인다.
  const serviceKey = key.includes("%") ? key : encodeURIComponent(key);

  let upstream;
  try {
    upstream = await fetch(`${UPSTREAM}${op}?serviceKey=${serviceKey}&${query}`, {
      signal: AbortSignal.timeout(9000),
    });
  } catch {
    return fail(502, "버스 정보 서버에 연결하지 못했어요.");
  }

  const headers = { "content-type": upstream.headers.get("content-type") ?? "application/json; charset=utf-8" };
  if (upstream.ok) {
    headers["cache-control"] = `public, s-maxage=${spec.cacheSeconds}, stale-while-revalidate=${spec.cacheSeconds}`;
  }
  return new Response(await upstream.text(), { status: upstream.status, headers });
}

// 앱(BusApi.items)은 {"error", "message"} 모양의 응답을 받으면 message를 화면에 보여 준다.
function fail(status, message) {
  return Response.json({ error: "proxy", message }, { status });
}
