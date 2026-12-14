import { Rng } from './random';

type Row = unknown[];

const ADDRESS_WORDS = [
  'blvd', 'avenue', 'road', 'street', 'court', 'place', 'square', 'terrace',
  'drive', 'lane', 'way', 'circle', 'park', 'hill', 'ridge', 'creek',
];

const CITY_WORDS = [
  'port', 'river', 'lake', 'north', 'south', 'east', 'west', 'old', 'new', 'upper',
];

const COMMENT_WORDS = [
  'carefully', 'special', 'requests', 'deposits', 'pending', 'unusual', 'accounts',
  'regular', 'packages', 'freight', 'final', 'deposits', 'instructions',
];

const FIRST_NAMES = [
  'Ava', 'Noah', 'Mia', 'Liam', 'Zoe', 'Ethan', 'Luna', 'Lucas', 'Iris', 'Hugo',
  'Nora', 'Felix', 'Elsa', 'Jonas', 'Maya', 'Oscar', 'Freya', 'Pablo', 'Amara', 'Silas',
];

const LAST_NAMES = [
  'Alvarez', 'Becker', 'Chen', 'Dubois', 'Eriksen', 'Fischer', 'Garcia', 'Hansen',
  'Ibrahim', 'Jensen', 'Kowalski', 'Lindgren', 'Moreau', 'Novak', 'Okafor', 'Petrov',
];

const COUNTRIES = [
  { country: 'United States', state: 'California', continent: 'North America' },
  { country: 'United States', state: 'New York', continent: 'North America' },
  { country: 'United States', state: 'Texas', continent: 'North America' },
  { country: 'Canada', state: 'Ontario', continent: 'North America' },
  { country: 'Brazil', state: 'Sao Paulo', continent: 'South America' },
  { country: 'France', state: 'Ile-de-France', continent: 'Europe' },
  { country: 'Germany', state: 'Bavaria', continent: 'Europe' },
  { country: 'Spain', state: 'Catalonia', continent: 'Europe' },
  { country: 'United Kingdom', state: 'England', continent: 'Europe' },
  { country: 'Sweden', state: 'Stockholm', continent: 'Europe' },
  { country: 'Japan', state: 'Tokyo', continent: 'Asia' },
  { country: 'India', state: 'Karnataka', continent: 'Asia' },
  { country: 'Australia', state: 'Victoria', continent: 'Oceania' },
  { country: 'South Africa', state: 'Western Cape', continent: 'Africa' },
];

const BAKEHOUSE_PRODUCTS = [
  'Chocolate Chunk Cookie', 'Vanilla Bean Cupcake', 'Sourdough Loaf', 'Butter Croissant',
  'Blueberry Muffin', 'Cinnamon Roll', 'Rye Bread', 'Lemon Tart', 'Almond Financier',
  'Pain au Chocolat', 'Focaccia', 'Apple Pie',
];

const SUPPLIER_INGREDIENTS = [
  'Organic flour', 'Single origin cocoa', 'Madagascar vanilla', 'Free range eggs',
  'Cultured butter', 'Stone ground sugar', 'Sea salt', 'Whole milk', 'Almond flour',
];

const REVIEW_TEMPLATES = [
  'The {product} arrived quickly and tasted fantastic, will order again.',
  'Very {quality} {product}, packaging could be a little more sturdy.',
  'I have bought this {product} many times, always consistent.',
  'Good {product} but a little {quality} for the price.',
  'Best {product} I have tried, my family loved it.',
];

const EVENT_TYPES = ['click', 'view', 'search', 'add_to_cart', 'purchase', 'share'];

const PLANS = ['free', 'pro', 'enterprise'];

const FEATURES = ['checkout_v2', 'search_ranker', 'recommendations'];

const SEGMENTS = ['all', 'new_users', 'returning_users', 'premium'];

const NY_ZIPS = [10001, 10011, 10019, 10036, 10055, 10069, 10115, 10121, 10155, 10260, 11201, 11215, 11354, 11697];

function pad(value: number, width = 2): string {
  return `${value}`.padStart(width, '0');
}

function isoDate(date: Date): string {
  return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())}`;
}

function isoTimestamp(date: Date): string {
  return `${isoDate(date)} ${pad(date.getUTCHours())}:${pad(date.getUTCMinutes())}:${pad(date.getUTCSeconds())}`;
}

function utcDate(year: number, month: number, day: number): Date {
  return new Date(Date.UTC(year, month - 1, day));
}

function addDays(date: Date, days: number): Date {
  return new Date(date.getTime() + days * 86400000);
}

function randomDate(rng: Rng, from: Date, to: Date): Date {
  const span = Math.max(1, to.getTime() - from.getTime());
  return new Date(from.getTime() + Math.floor(rng.float(0, 1) * span));
}

function randomTimestamp(rng: Rng, from: Date, to: Date): Date {
  const span = Math.max(1, to.getTime() - from.getTime());
  return new Date(from.getTime() + Math.floor(rng.float(0, 1) * span));
}

const REGIONS = ['AFRICA', 'AMERICA', 'ASIA', 'EUROPE', 'MIDDLE EAST'];

const NATIONS: { name: string; region: number }[] = [
  { name: 'ALGERIA', region: 0 },
  { name: 'ARGENTINA', region: 1 },
  { name: 'BRAZIL', region: 1 },
  { name: 'CANADA', region: 1 },
  { name: 'EGYPT', region: 4 },
  { name: 'ETHIOPIA', region: 0 },
  { name: 'FRANCE', region: 3 },
  { name: 'GERMANY', region: 3 },
  { name: 'INDIA', region: 2 },
  { name: 'INDONESIA', region: 2 },
  { name: 'IRAN', region: 4 },
  { name: 'IRAQ', region: 4 },
  { name: 'JAPAN', region: 2 },
  { name: 'JORDAN', region: 4 },
  { name: 'KENYA', region: 0 },
  { name: 'MOROCCO', region: 0 },
  { name: 'MOZAMBIQUE', region: 0 },
  { name: 'ROMANIA', region: 3 },
  { name: 'SAUDI ARABIA', region: 4 },
  { name: 'VIETNAM', region: 2 },
  { name: 'RUSSIA', region: 3 },
  { name: 'UNITED KINGDOM', region: 3 },
  { name: 'UNITED STATES', region: 1 },
  { name: 'VENEZUELA', region: 1 },
  { name: 'ZIMBABWE', region: 0 },
];

const MARKET_SEGMENTS = ['AUTOMOBILE', 'BUILDING', 'FURNITURE', 'MACHINERY', 'HOUSEHOLD', 'TECHNOLOGY'];

const PART_TYPES = [
  'STANDARD ANODIZED', 'SMALL PLATED', 'MEDIUM POLISHED', 'LARGE BRUSHED', 'ECONOMY BURNISHED',
  'PROMO POLISHED', 'ULTRA BROWNISH', 'MEDIUM BURNISHED',
];

const PART_CONTAINERS = [
  'SM CASE', 'SM BOX', 'SM PACK', 'SM CAN', 'SM JAR', 'SM PKG', 'SM CARTON', 'WRAP CASE',
];

const PART_COLORS = ['almond', 'antique', 'aquamarine', 'azure', 'beige', 'bisque', 'black', 'blanched'];

const PART_QUALIFIERS = ['blush', 'burnished', 'coral', 'cornflower', 'cream', 'frosted', 'golden', 'heavy'];

const ORDER_STATUSES = ['O', 'F', 'P'];

const ORDER_PRIORITIES = ['1-URGENT', '2-HIGH', '3-MEDIUM', '4-NOT SPECIFIED', '5-LOW'];

const SHIP_INSTRUCTIONS = ['DELIVER IN PERSON', 'COLLECT COD', 'NONE', 'TAKE BACK RETURN'];

const SHIP_MODES = ['REG AIR', 'AIR', 'RAIL', 'SHIP', 'TRUCK', 'MAIL', 'FOB'];

const PAYMENT_METHODS = ['Cash', 'Visa', 'MasterCard', 'Amex', 'PayPal'];

const FRANCHISE_SIZES = ['Small', 'Medium', 'Large'];

const TAXI_PAYMENTS = ['Credit Card', 'Cash', 'No Charge', 'Dispute'];

function genRegion(): Row[] {
  const rng = new Rng('samples.tpch.region');
  return REGIONS.map((name, index) => [
    index,
    name,
    `comments about ${name.toLowerCase()} region ${rng.int(1, 9999)}`,
  ]);
}

function genNation(): Row[] {
  const rng = new Rng('samples.tpch.nation');
  return NATIONS.map((nation, index) => [
    index,
    nation.name,
    nation.region,
    `nation comment ${rng.int(1000, 9999)}`,
  ]);
}

function genCustomer(): Row[] {
  const rng = new Rng('samples.tpch.customer');
  const rows: Row[] = [];
  for (let i = 0; i < 1500; i += 1) {
    rows.push([
      i + 1,
      `Customer#${`${i + 1}`.padStart(9, '0')}`,
      `${rng.phrase(CITY_WORDS, 2)} ${rng.phrase(ADDRESS_WORDS, 1)} ${rng.int(1, 9999)}`,
      rng.int(0, 24),
      `${rng.int(10, 99)}-${rng.int(100, 999)}-${rng.int(1000, 9999)}`,
      rng.decimal(-999.99, 9999.99, 2),
      rng.pick(MARKET_SEGMENTS),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genSupplier(): Row[] {
  const rng = new Rng('samples.tpch.supplier');
  const rows: Row[] = [];
  for (let i = 0; i < 100; i += 1) {
    rows.push([
      i + 1,
      `Supplier#${`${i + 1}`.padStart(9, '0')}`,
      `${rng.phrase(CITY_WORDS, 2)} ${rng.phrase(ADDRESS_WORDS, 1)} ${rng.int(1, 9999)}`,
      rng.int(0, 24),
      `${rng.int(10, 99)}-${rng.int(100, 999)}-${rng.int(1000, 9999)}`,
      rng.decimal(-999.99, 9999.99, 2),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genPart(): Row[] {
  const rng = new Rng('samples.tpch.part');
  const rows: Row[] = [];
  for (let i = 0; i < 800; i += 1) {
    rows.push([
      i + 1,
      `${rng.pick(PART_COLORS)} ${rng.pick(PART_QUALIFIERS)} ${rng.pick(PART_COLORS)} ${rng.pick(PART_QUALIFIERS)}`,
      `Manufacturer#${rng.int(1, 5)}`,
      `Brand#${rng.int(1, 5)}`,
      rng.pick(PART_TYPES),
      rng.int(1, 50),
      rng.pick(PART_CONTAINERS),
      rng.decimal(900, 2000, 2),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genPartsupp(): Row[] {
  const rng = new Rng('samples.tpch.partsupp');
  const rows: Row[] = [];
  for (let i = 0; i < 2000; i += 1) {
    const partKey = (i % 800) + 1;
    const suppKey = ((i * 7 + Math.floor(i / 800)) % 100) + 1;
    rows.push([
      partKey,
      suppKey,
      rng.int(1, 9999),
      rng.decimal(1, 1000, 2),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genOrders(): Row[] {
  const rng = new Rng('samples.tpch.orders');
  const rows: Row[] = [];
  const from = utcDate(1992, 1, 1);
  const to = utcDate(1998, 12, 1);
  for (let i = 0; i < 3000; i += 1) {
    const orderDate = randomDate(rng, from, to);
    rows.push([
      i + 1,
      rng.int(1, 1500),
      rng.pick(ORDER_STATUSES),
      rng.decimal(100, 100000, 2),
      isoDate(orderDate),
      rng.pick(ORDER_PRIORITIES),
      `Clerk#${`${rng.int(1, 9999)}`.padStart(9, '0')}`,
      rng.int(0, 1),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genLineitem(): Row[] {
  const rng = new Rng('samples.tpch.lineitem');
  const rows: Row[] = [];
  const from = utcDate(1992, 1, 1);
  const to = utcDate(1998, 10, 1);
  for (let i = 0; i < 6000; i += 1) {
    const shipDate = randomDate(rng, from, to);
    const commitDate = addDays(shipDate, rng.int(1, 30));
    const receiptDate = addDays(commitDate, rng.int(1, 30));
    rows.push([
      rng.int(1, 3000),
      rng.int(1, 800),
      rng.int(1, 100),
      rng.int(1, 7),
      rng.int(1, 50),
      rng.decimal(1000, 100000, 2),
      rng.decimal(0, 0.1, 2),
      rng.decimal(0, 0.08, 2),
      rng.pick(['A', 'N', 'R']),
      rng.pick(['F', 'O']),
      isoDate(shipDate),
      isoDate(commitDate),
      isoDate(receiptDate),
      rng.pick(SHIP_INSTRUCTIONS),
      rng.pick(SHIP_MODES),
      rng.phrase(COMMENT_WORDS, 5),
    ]);
  }
  return rows;
}

function genTrips(): Row[] {
  const rng = new Rng('samples.nyctaxi.trips');
  const rows: Row[] = [];
  const from = utcDate(2019, 1, 1);
  const to = utcDate(2020, 6, 30);
  for (let i = 0; i < 5000; i += 1) {
    const pickup = randomTimestamp(rng, from, to);
    const dropoff = new Date(pickup.getTime() + rng.int(3, 120) * 60000);
    const distance = rng.decimal(0.3, 40, 2);
    const fare = rng.decimal(3, 120, 2);
    const tip = rng.decimal(0, 30, 2);
    rows.push([
      isoTimestamp(pickup),
      isoTimestamp(dropoff),
      distance,
      fare,
      tip,
      Math.round((fare + tip + rng.decimal(0, 6, 2)) * 100) / 100,
      rng.int(1, 6),
      rng.pick(NY_ZIPS),
      rng.pick(NY_ZIPS),
      rng.pick(TAXI_PAYMENTS),
    ]);
  }
  return rows;
}

function genSalesTransactions(): Row[] {
  const rng = new Rng('samples.bakehouse.sales_transactions');
  const rows: Row[] = [];
  const from = utcDate(2018, 1, 1);
  const to = utcDate(2020, 12, 31);
  for (let i = 0; i < 1000; i += 1) {
    const quantity = rng.int(1, 10);
    const unitPrice = rng.decimal(1.5, 45, 2);
    rows.push([
      i + 1,
      rng.int(1, 300),
      rng.int(1, 50),
      isoTimestamp(randomTimestamp(rng, from, to)),
      rng.pick(BAKEHOUSE_PRODUCTS),
      quantity,
      unitPrice,
      Math.round(quantity * unitPrice * 100) / 100,
      rng.pick(PAYMENT_METHODS),
    ]);
  }
  return rows;
}

function genSalesCustomers(): Row[] {
  const rng = new Rng('samples.bakehouse.sales_customers');
  const rows: Row[] = [];
  for (let i = 0; i < 300; i += 1) {
    const first = rng.pick(FIRST_NAMES);
    const last = rng.pick(LAST_NAMES);
    const place = rng.pick(COUNTRIES);
    const birth = randomDate(rng, utcDate(1950, 1, 1), utcDate(2005, 12, 31));
    rows.push([
      i + 1,
      first,
      last,
      `${first.toLowerCase()}.${last.toLowerCase()}${i + 1}@example.com`,
      `+1-${rng.int(200, 989)}-${rng.int(200, 999)}-${rng.int(1000, 9999)}`,
      `${rng.int(1, 9999)} ${rng.phrase(CITY_WORDS, 1)} ${rng.phrase(ADDRESS_WORDS, 1)}`,
      rng.pick(CITY_WORDS),
      place.state,
      place.country,
      place.continent,
      rng.pick(['Female', 'Male', 'Non-binary']),
      isoDate(birth),
    ]);
  }
  return rows;
}

function genSalesFranchises(): Row[] {
  const rng = new Rng('samples.bakehouse.sales_franchises');
  const rows: Row[] = [];
  for (let i = 0; i < 50; i += 1) {
    const place = rng.pick(COUNTRIES);
    const city = `${rng.pick(CITY_WORDS)} ${rng.pick(CITY_WORDS)}`;
    rows.push([
      i + 1,
      `${city} ${rng.pick(['Bakehouse', 'Bakery', 'Patisserie'])}`,
      city,
      place.country,
      rng.pick(FRANCHISE_SIZES),
      rng.decimal(500, 5000, 2),
      isoDate(randomDate(rng, utcDate(2005, 1, 1), utcDate(2020, 1, 1))),
      rng.int(1, 100),
    ]);
  }
  return rows;
}

function genSalesSuppliers(): Row[] {
  const rng = new Rng('samples.bakehouse.sales_suppliers');
  const rows: Row[] = [];
  for (let i = 0; i < 100; i += 1) {
    const place = rng.pick(COUNTRIES);
    const name = `${rng.pick(CITY_WORDS)} ${rng.pick(['Supply Co', 'Provisions', 'Ingredients'])}`;
    rows.push([
      i + 1,
      name,
      rng.pick(SUPPLIER_INGREDIENTS),
      `${rng.pick(CITY_WORDS)} ${rng.pick(CITY_WORDS)}`,
      place.country,
      `supplier${i + 1}@example.com`,
      `+1-${rng.int(200, 989)}-${rng.int(200, 999)}-${rng.int(1000, 9999)}`,
    ]);
  }
  return rows;
}

function genMediaCustomerReviews(): Row[] {
  const rng = new Rng('samples.bakehouse.media_customer_reviews');
  const rows: Row[] = [];
  for (let i = 0; i < 500; i += 1) {
    const product = rng.pick(BAKEHOUSE_PRODUCTS);
    rows.push([
      i + 1,
      rng.int(1, 300),
      rng.int(1, 100),
      isoDate(randomDate(rng, utcDate(2019, 1, 1), utcDate(2024, 6, 30))),
      rng.int(1, 5),
      rng
        .pick(REVIEW_TEMPLATES)
        .replace('{product}', product.toLowerCase())
        .replace('{quality}', rng.pick(['excellent', 'solid', 'mediocre', 'lovely'])),
    ]);
  }
  return rows;
}

function genMediaGoldReviewsChunked(): Row[] {
  const rng = new Rng('samples.bakehouse.media_gold_reviews_chunked');
  const rows: Row[] = [];
  for (let i = 0; i < 200; i += 1) {
    rows.push([
      i + 1,
      rng.int(1, 500),
      rng.phrase(COMMENT_WORDS, 8),
      rng.int(1, 3),
    ]);
  }
  return rows;
}

function genMyEvents(): Row[] {
  const rng = new Rng('workspace.default.my_events');
  const rows: Row[] = [];
  const from = utcDate(2023, 1, 1);
  const to = utcDate(2024, 12, 31);
  for (let i = 0; i < 2000; i += 1) {
    const eventType = rng.pick(EVENT_TYPES);
    const userId = rng.int(1, 500);
    const country = rng.bool(0.96) ? rng.pick(['US', 'DE', 'GB', 'FR', 'JP', 'BR', 'IN', 'CA']) : null;
    rows.push([
      i + 1,
      userId,
      eventType,
      isoTimestamp(randomTimestamp(rng, from, to)),
      JSON.stringify({ userId, eventType, session: `s-${rng.int(1000, 9999)}`, value: rng.decimal(0, 100, 2) }),
      country,
    ]);
  }
  return rows;
}

function genDimUsers(): Row[] {
  const rng = new Rng('workspace.default.dim_users');
  const rows: Row[] = [];
  for (let i = 0; i < 500; i += 1) {
    const first = rng.pick(FIRST_NAMES);
    const last = rng.pick(LAST_NAMES);
    rows.push([
      i + 1,
      `${first.toLowerCase()}.${last.toLowerCase()}${i + 1}@example.com`,
      `${first} ${last}`,
      isoDate(randomDate(rng, utcDate(2021, 1, 1), utcDate(2024, 12, 31))),
      rng.pick(PLANS),
      rng.bool(0.85),
    ]);
  }
  return rows;
}

function genFeatureDaily(): Row[] {
  const rng = new Rng('workspace.default.feature_daily');
  const rows: Row[] = [];
  const start = utcDate(2023, 1, 1);
  for (let day = 0; day < 500; day += 1) {
    const dt = addDays(start, day);
    for (const feature of FEATURES) {
      rows.push([
        isoDate(dt),
        feature,
        rng.decimal(0, 100, 4),
        rng.pick(SEGMENTS),
      ]);
    }
  }
  return rows;
}

const GENERATORS: Record<string, () => Row[]> = {
  'samples.tpch.region': genRegion,
  'samples.tpch.nation': genNation,
  'samples.tpch.customer': genCustomer,
  'samples.tpch.supplier': genSupplier,
  'samples.tpch.part': genPart,
  'samples.tpch.partsupp': genPartsupp,
  'samples.tpch.orders': genOrders,
  'samples.tpch.lineitem': genLineitem,
  'samples.nyctaxi.trips': genTrips,
  'samples.bakehouse.sales_transactions': genSalesTransactions,
  'samples.bakehouse.sales_customers': genSalesCustomers,
  'samples.bakehouse.sales_franchises': genSalesFranchises,
  'samples.bakehouse.sales_suppliers': genSalesSuppliers,
  'samples.bakehouse.media_customer_reviews': genMediaCustomerReviews,
  'samples.bakehouse.media_gold_reviews_chunked': genMediaGoldReviewsChunked,
  'workspace.default.my_events': genMyEvents,
  'workspace.default.dim_users': genDimUsers,
  'workspace.default.feature_daily': genFeatureDaily,
};

/** Generates the rows of a sample table, or `undefined` when the table is virtual. */
export function generateSampleRows(key: string): Row[] | undefined {
  const generator = GENERATORS[key];
  return generator ? generator() : undefined;
}
