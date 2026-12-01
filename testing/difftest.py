"""Randomized differential testing of SQL query pairs on DuckDB.

For each pair, generate small random databases that satisfy the pair's integrity
constraints (rejection sampling), run both queries, and compare the results as bags.
A difference is a confirmed counterexample (NEQ). If no difference is found within the
budget, the pair is reported as NO_DIFF (no evidence of non-equivalence, not a proof).
Pairs whose queries DuckDB cannot run, or whose constraints we cannot enforce,
are reported as UNSUPPORTED.

Input: VeriEQL-style jsonlines (schema, constraint, pair).
"""
import argparse, collections, datetime, json, math, random, re, sys, time, decimal
import os
import duckdb
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))   # python -I does not add this folder
import normalize   # rewrites each query into DuckDB's dialect (testing/normalize.py)

TYPE_MAP = {'INT': 'INTEGER', 'VARCHAR': 'VARCHAR', 'DATE': 'DATE', 'BOOLEAN': 'BOOLEAN',
            'BOOL': 'BOOLEAN', 'NUMERIC': 'DOUBLE', 'TIME': 'TIME'}
UNSUPPORTED_CONSTRAINTS = {'inc', 'consec'}


def sql_type(t):
    return 'VARCHAR' if t.startswith('ENUM') else TYPE_MAP.get(t, 'VARCHAR')


def domain(t, pk=False):
    if t.startswith('ENUM'):
        vals = t.split(',')[1:]
        return [v for v in vals if v != 'NULL']
    if t in ('INT', 'NUMERIC'):
        return list(range(0, 10)) if pk else list(range(-1, 5))
    if t == 'VARCHAR':
        return ['a', 'b', 'c', 'd', 'e', 'f'] if pk else ['a', 'b', 'c']
    if t == 'DATE':
        base = datetime.date(2020, 1, 1)
        return [base + datetime.timedelta(days=d) for d in (range(10) if pk else (0, 1, 2, 31, 365))]
    if t in ('BOOLEAN', 'BOOL'):
        return [True, False]
    if t == 'TIME':
        return [datetime.time(h, 0) for h in (range(10) if pk else (0, 8, 12, 18))]
    return ['a', 'b', 'c']


def split_col(ref, schema):
    for t in sorted(schema, key=len, reverse=True):
        if ref.startswith(t + '__'):
            return t, ref[len(t) + 2:]
    raise KeyError(ref)


def expr_sql(e, schema, alias_of):
    """Translate a VeriEQL constraint expression into SQL over aliased tables."""
    if isinstance(e, dict) and 'value' in e:
        t, c = split_col(e['value'], schema)
        return f'{alias_of(t)}."{c}"'
    if isinstance(e, dict) and 'literal' in e:
        return "'" + str(e['literal']).replace("'", "''") + "'"
    if isinstance(e, (int, float)):
        return str(e)
    op = list(e.keys())[0]
    args = e[op]
    binops = {'gte': '>=', 'gt': '>', 'lte': '<=', 'lt': '<', 'neq': '<>', 'eq': '='}
    if op in binops:
        return f'({expr_sql(args[0], schema, alias_of)} {binops[op]} {expr_sql(args[1], schema, alias_of)})'
    if op == 'between':
        return f'({expr_sql(args[0], schema, alias_of)} BETWEEN {args[1]} AND {args[2]})'
    if op == 'in':
        lst = ', '.join(expr_sql(x, schema, alias_of) for x in args[1])
        return f'({expr_sql(args[0], schema, alias_of)} IN ({lst}))'
    if op == 'imply':
        return f'((NOT {expr_sql(args[0], schema, alias_of)}) OR {expr_sql(args[1], schema, alias_of)})'
    raise NotImplementedError(op)


def tables_in(e, schema, acc):
    if isinstance(e, dict) and 'value' in e:
        acc.add(split_col(e['value'], schema)[0])
    elif isinstance(e, dict):
        for v in e.values():
            tables_in(v, schema, acc)
    elif isinstance(e, list):
        for v in e:
            tables_in(v, schema, acc)
    return acc


class Instance:
    def __init__(self, item):
        self.schema = {t.upper(): {c.upper(): ty for c, ty in cols.items()} for t, cols in item['schema'].items()}
        self.constraints = item.get('constraint') or []
        if item.get('contain_unsupported_constraints'):
            self.constraints = None
        self.notnull, self.pk, self.fk, self.checks = set(), collections.defaultdict(list), [], []
        self.supported = self.constraints is not None
        for con in self.constraints or []:
            k = list(con.keys())[0]
            v = con[k]
            if k in UNSUPPORTED_CONSTRAINTS:
                self.supported = False
            elif k == 'not_null':
                self.notnull.add(split_col(v['value'], self.schema))
            elif k == 'primary':
                cols = [split_col(x['value'], self.schema) for x in v]
                for t, c in cols:
                    self.pk[t].append(c)
                    self.notnull.add((t, c))
            elif k == 'foreign':
                self.fk.append((split_col(v[0]['value'], self.schema), split_col(v[1]['value'], self.schema)))
            else:
                self.checks.append(con)

    def create(self, con):
        for t, cols in self.schema.items():
            con.execute(f'DROP TABLE IF EXISTS "{t}"')
            con.execute(f'CREATE TABLE "{t}" (' + ', '.join(f'"{c}" {sql_type(ty)}' for c, ty in cols.items()) + ')')

    def random_db(self, rng, max_rows):
        db = {}
        order = list(self.schema)
        for t in order:
            cols = self.schema[t]
            n = rng.randint(0, max_rows)
            pkcols = self.pk.get(t, [])
            rows = []
            for _ in range(n):
                row = {}
                for c, ty in cols.items():
                    dom = domain(ty, pk=c in pkcols)
                    if (t, c) not in self.notnull and rng.random() < 0.15:
                        row[c] = None
                    else:
                        row[c] = rng.choice(dom)
                rows.append(row)
            if pkcols:  # enforce key uniqueness
                seen, uniq = set(), []
                for r in rows:
                    key = tuple(r[c] for c in pkcols)
                    if key not in seen:
                        seen.add(key)
                        uniq.append(r)
                rows = uniq
            db[t] = rows
        for (ct, cc), (pt, pc) in self.fk:  # repair foreign keys
            parent_vals = [r[pc] for r in db.get(pt, []) if r[pc] is not None]
            for r in db.get(ct, []):
                if r[cc] is None:
                    continue
                if parent_vals:
                    r[cc] = rng.choice(parent_vals)
                elif (ct, cc) not in self.notnull:
                    r[cc] = None
                else:
                    db[ct] = []
                    break
        return db

    def load(self, con, db):
        for t, rows in db.items():
            con.execute(f'DELETE FROM "{t}"')
            if rows:
                cols = list(self.schema[t])
                con.executemany(f'INSERT INTO "{t}" VALUES (' + ', '.join('?' * len(cols)) + ')',
                                [[r[c] for c in cols] for r in rows])

    def valid(self, con):
        for (ct, cc), (pt, pc) in self.fk:
            q = (f'SELECT COUNT(*) FROM "{ct}" c WHERE c."{cc}" IS NOT NULL AND NOT EXISTS '
                 f'(SELECT 1 FROM "{pt}" p WHERE p."{pc}" = c."{cc}")')
            if con.execute(q).fetchone()[0]:
                return False
        for chk in self.checks:
            ts = sorted(tables_in(chk, self.schema, set()))
            alias = {t: f't{i}' for i, t in enumerate(ts)}
            cond = expr_sql(chk, self.schema, lambda t: alias[t])
            frm = ', '.join(f'"{t}" {alias[t]}' for t in ts)
            if con.execute(f'SELECT COUNT(*) FROM {frm} WHERE ({cond}) IS FALSE').fetchone()[0]:
                return False
        return True


def norm(v):
    if isinstance(v, float):
        if math.isnan(v):
            return 'NaN'   # NaN != NaN in Python: without this, two identical results would differ
        return round(v, 6)
    if isinstance(v, decimal.Decimal):
        return round(float(v), 6)
    return v


def bag(rows):
    return collections.Counter(tuple(norm(x) for x in r) for r in rows)


SQL_FUNCTIONS = {'COUNT', 'SUM', 'AVG', 'MIN', 'MAX', 'CAST', 'COALESCE', 'EXISTS', 'IN', 'ABS', 'IF', 'CONCAT',
                 'UPPER', 'LOWER', 'LENGTH', 'SUBSTRING', 'ROUND', 'NULLIF', 'VALUES', 'ANY', 'ALL', 'NOT', 'AND', 'OR'}


def predicates(item, queries):
    """Uninterpreted predicates such as B(X) over a table alias (VeriEQL's symbolic predicates)."""
    if not item.get('has-symbolic-predicates'):
        return {}
    names = {}
    for q in queries:
        for name, args in re.findall(r'\b([A-Za-z_]\w*)\s*\(\s*([A-Za-z_]\w*(?:\s*,\s*[A-Za-z_]\w*)*)\s*\)', q):
            if name.upper() not in SQL_FUNCTIONS:
                names[name] = len(args.split(','))
    return names


def define_predicates(con, names, salt):
    """A random predicate over whole rows: a new one for every random database."""
    for n, k in names.items():
        params = ', '.join(f'r{i}' for i in range(k))
        # the values of the row only: B(X) may name a table alias (a row) or, when a column has the same
        # name, that column, and both must give the same answer for the same values
        body = " || '|' || ".join(f"regexp_replace(coalesce(CAST(r{i} AS VARCHAR), 'NULL'), '''[^'']*'': |[{{}}]', '', 'g')"
                                  for i in range(k))
        con.execute(f"CREATE OR REPLACE MACRO {n}({params}) AS (hash({body} || '{n}{salt}') % 2 = 0)")


def check_pair(item, budget, trials, seed, max_rows, dialect=''):
    inst = Instance(item)
    if not inst.supported:
        return {'state': 'UNSUPPORTED', 'reason': 'constraints'}
    q1, q2 = [normalize.to_duckdb(q.strip().rstrip(';'), dialect) for q in item['pair']]
    preds = predicates(item, (q1, q2))
    con = duckdb.connect()
    define_predicates(con, preds, 0)
    try:
        inst.create(con)
        for q in (q1, q2):
            con.execute(f'EXPLAIN {q}')
    except Exception as e:
        return {'state': 'UNSUPPORTED', 'reason': 'duckdb: ' + str(e).split('\n')[0][:200]}
    rng = random.Random(seed)
    start, tested, rejected = time.time(), 0, 0
    while tested < trials and time.time() - start < budget:
        db = inst.random_db(rng, max_rows)
        inst.load(con, db)
        define_predicates(con, preds, tested)
        try:
            if not inst.valid(con):
                rejected += 1
                if rejected > 50 * trials:
                    break
                continue
        except Exception as e:
            return {'state': 'UNSUPPORTED', 'reason': 'constraint check: ' + str(e)[:200]}
        tested += 1
        try:
            r1 = con.execute(q1).fetchall()
            r2 = con.execute(q2).fetchall()
        except Exception as e:
            # DuckDB's strict typing can reject queries other engines accept: be conservative
            return {'state': 'UNSUPPORTED', 'reason': 'runtime: ' + str(e).split('\n')[0][:200], 'tested': tested}
        if bag(r1) != bag(r2):
            return {'state': 'NEQ', 'tested': tested, 'time': round(time.time() - start, 3),
                    'counterexample': {t: [list(map(str, r.values())) for r in rows] for t, rows in db.items()}}
    if tested == 0:
        return {'state': 'UNSUPPORTED', 'reason': 'no valid database generated'}
    return {'state': 'NO_DIFF', 'tested': tested, 'time': round(time.time() - start, 3)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('-f', '--file', required=True)
    ap.add_argument('-o', '--out', required=True)
    ap.add_argument('--budget', type=float, default=20.0, help='seconds per pair')
    ap.add_argument('--trials', type=int, default=500, help='max random databases per pair')
    ap.add_argument('--max-rows', type=int, default=4)
    ap.add_argument('--seed', type=int, default=2026)
    ap.add_argument('--dialect', default='', help='dialect of the queries: calcite, spark, or empty')
    a = ap.parse_args()
    with open(a.file) as f, open(a.out, 'w') as w:
        for line in f:
            item = json.loads(line)
            res = check_pair(item, a.budget, a.trials, a.seed, a.max_rows, a.dialect)
            res['index'] = item.get('index')
            w.write(json.dumps(res, default=str) + '\n')
            w.flush()


if __name__ == '__main__':
    main()
