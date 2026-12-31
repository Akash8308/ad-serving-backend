// k6 load test for the serve path (PRF-01 / PRF-02, LLD section 12).
//   docker compose up -d && SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run
//   k6 run perf/serve-load.js                       # defaults below
//   k6 run -e BASE_URL=http://localhost:8080 -e CAMPAIGNS=20 -e RATE=500 perf/serve-load.js
// DEV ONLY: uses the dev-profile fixtures (dev-token advertiser auth, publisher key dev-publisher-key-101).
import http from 'k6/http';
import { check, fail } from 'k6';
import { uuidv4 } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const ADVERTISER = __ENV.ADVERTISER || '00000000-0000-0000-0000-0000000000a1';
const PUBLISHER = __ENV.PUBLISHER || 'pub-101';
const PUBLISHER_KEY = __ENV.PUBLISHER_KEY || 'dev-publisher-key-101';
const CAMPAIGNS = parseInt(__ENV.CAMPAIGNS || '20', 10);

export const options = {
  scenarios: {
    serve: {
      executor: 'constant-arrival-rate',
      rate: parseInt(__ENV.RATE || '300', 10),
      timeUnit: '1s',
      duration: __ENV.DURATION || '60s',
      preAllocatedVUs: 50,
      maxVUs: 200,
    },
  },
  thresholds: {
    'http_req_duration{name:serve}': ['p(95)<100'],
    'http_req_failed{name:serve}': ['rate<0.01'],
  },
};

const advertiserHeaders = { 'Content-Type': 'application/json', Authorization: `Bearer ${ADVERTISER}` };

export function setup() {
  const now = Date.now();
  for (let i = 0; i < CAMPAIGNS; i++) {
    const body = {
      name: `load-${i}`,
      bidMinor: 100 + i,
      currency: 'INR',
      totalBudgetMinor: 1_000_000_000,
      dailyBudgetMinor: 1_000_000_000,
      startAt: new Date(now - 60_000).toISOString(),
      endAt: new Date(now + 24 * 3600_000).toISOString(),
      targeting: { keywords: ['shoes', `kw${i % 5}`], categories: ['sports'], regions: ['IN'], audienceSegments: [] },
      ads: [{ format: 'BANNER', headline: `Ad ${i}`, creativeUrl: 'https://cdn.example.com/a.png',
              destinationUrl: 'https://shop.example.com/' }],
    };
    const created = http.post(`${BASE_URL}/api/v1/campaigns`, JSON.stringify(body), { headers: advertiserHeaders });
    if (created.status !== 201) fail(`create campaign failed: ${created.status} ${created.body}`);
    const id = created.json('id');
    const activated = http.post(`${BASE_URL}/api/v1/campaigns/${id}/activate`, null, { headers: advertiserHeaders });
    if (activated.status !== 200) fail(`activate failed: ${activated.status} ${activated.body}`);
  }
}

export default function () {
  const body = {
    publisherId: PUBLISHER,
    requestId: uuidv4(),
    pageUrl: 'https://news.example.com/sports',
    keywords: ['shoes'],
    categories: ['sports'],
    region: 'IN-MH',
    adFormat: 'BANNER',
    audienceSegments: [],
  };
  const res = http.post(`${BASE_URL}/api/v1/ads/serve`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'X-Publisher-Key': PUBLISHER_KEY },
    tags: { name: 'serve' },
  });
  check(res, { 'status 200': (r) => r.status === 200 });
}
