"""How the shared benchmarks were written in each verifier's input format (run once; the outputs are in the repo).

Only the FORMAT is converted: query text is copied verbatim from the source suite, and the schema
(tables, types, NOT NULL, keys) is written in each tool's syntax. Nothing is rewritten by hand.
The one deliberate difference: QED's parser cannot read foreign keys, so they are left out for QED.

Shared benchmark   Source (verbatim)                                 Converted to
calcite232         Calcite suite as released with SPES, with          SQLSolver (source schema), VeriEQL/testing,
                   SQLSolver's Calcite schema (see the 2025 package)  QED, SPES
spark127           SQLSolver's Spark SQL rule pairs (same schema      VeriEQL/testing, QED
                   as calcite232)
literature64       VeriEQL's Literature suite (one schema per pair)   SQLSolver, QED

Usage: python3 setup/convert_benchmarks.py   (from the repository folder)
"""
import json, os, re, shutil

def parse_ddl(ddl):
    """Parse the simple MySQL DDL used by SQLSolver into tables, NOT NULL, PK, FK."""
    tables, notnull, pks, fks = {}, [], [], []
    for m in re.finditer(r'CREATE TABLE\s+`?(\w+)`?\s*\((.*?)\);', ddl, re.S | re.I):
        t, body = m.group(1).upper(), m.group(2)
        cols = {}
        for line in body.split('\n'):
            line = line.strip().rstrip(',')
            cm = re.match(r'`?(\w+)`?\s+(\w+)(\(\d+\))?(.*)$', line)
            if not cm or cm.group(1).upper() in ('PRIMARY', 'CONSTRAINT', 'UNIQUE', 'KEY', 'FOREIGN'):
                pk = re.match(r'PRIMARY KEY\s*\(([^)]*)\)', line, re.I)
                if pk:
                    pks.append([(t, c.strip(' `').upper()) for c in pk.group(1).split(',')])
                continue
            c, ty, rest = cm.group(1).upper(), cm.group(2).lower(), cm.group(4).lower()
            cols[c] = {'int': 'INT', 'integer': 'INT', 'bigint': 'INT', 'tinyint': 'INT',
                       'varchar': 'VARCHAR', 'char': 'VARCHAR', 'text': 'VARCHAR',
                       'date': 'DATE', 'boolean': 'BOOLEAN', 'bool': 'BOOLEAN',
                       'decimal': 'NUMERIC', 'double': 'NUMERIC', 'float': 'NUMERIC'}.get(ty, 'VARCHAR')
            if 'not null' in rest:
                notnull.append((t, c))
            if 'primary key' in rest:
                pks.append([(t, c)])
            fk = re.search(r'references\s+`?(\w+)`?\s*\(\s*`?(\w+)`?\s*\)', rest)
            if fk:
                fks.append(((t, c), (fk.group(1).upper(), fk.group(2).upper())))
        tables[t] = cols
    return tables, notnull, pks, fks

def ref(t, c):
    return {'value': f'{t}__{c}'}

def qed_ddl(ddl):
    """Write a schema in the DDL that QED's parser reads (its README): no foreign keys, which it does not
    support yet; no backticks, since it quotes identifiers with double quotes (backticks made it skip every
    table); keys as table-level PRIMARY KEY (...) clauses; and no explicit NULL, which is the default."""
    out = []
    for m in re.finditer(r'CREATE TABLE\s+`?(\w+)`?\s*\((.*?)\);', ddl, re.S | re.I):
        t, body = m.group(1), m.group(2)
        cols, keys = [], []
        for line in body.split('\n'):
            line = line.strip().rstrip(',').replace('`', '')
            if not line:
                continue
            line = re.sub(r'\s+references\s+\w+\s*\([^)]*\)', '', line, flags=re.I)
            if re.match(r'primary\s+key', line, re.I):
                keys.append(line)
                continue
            if re.search(r'\bprimary\s+key\b', line, re.I):
                line = re.sub(r'\s+primary\s+key\b', '', line, flags=re.I)
                keys.append(f'PRIMARY KEY ({line.split()[0]})')
            line = re.sub(r'(?<!not)\s+null\b', '', line, flags=re.I)
            cols.append('    ' + ' '.join(line.split()))
        out.append(f'CREATE TABLE {t} (\n' + ',\n'.join(cols + ['    ' + k for k in keys]) + '\n);')
    return '\n\n'.join(out) + '\n'


def fix_qed_files():
    """Rewrite the schema part (the CREATE TABLE statements) of every QED input file with qed_ddl.
    The queries, which follow the schema, are kept verbatim."""
    import glob
    for f in sorted(glob.glob('benchmarks-qed/*/*.sql')):
        text = open(f).read()
        stmts = [x for x in re.split(r';\s*\n', text) if x.strip()]
        ddl = ';\n'.join(x for x in stmts if x.strip().upper().startswith('CREATE')) + ';'
        queries = [x.strip().rstrip(';') for x in stmts if not x.strip().upper().startswith('CREATE')]
        write(f, qed_ddl(ddl).strip() + '\n\n' + ''.join(q + ';\n\n' for q in queries).rstrip('\n') + '\n')

def ddl_from_verieql(schema, constraint):
    """Write a VeriEQL schema (JSON) as MySQL DDL, with primary and foreign keys."""
    pks = {}
    fks = {}
    for c in constraint or []:
        if 'primary' in c:
            cols = [v['value'].split('__') for v in c['primary']]
            pks.setdefault(cols[0][0], []).append([x[1] for x in cols])
        if 'foreign' in c:
            (t, col), (t2, col2) = [v['value'].split('__') for v in c['foreign']]
            fks[(t, col)] = (t2, col2)
    out = []
    for t, cols in schema.items():
        lines = []
        for col, ty in cols.items():
            sql_ty = 'int' if ty == 'INT' else 'varchar(255)'
            line = f'    {col} {sql_ty}'
            if (t, col) in fks:
                line += ' references {}({})'.format(*fks[(t, col)])
            lines.append(line)
        for pk in pks.get(t, [])[:1]:
            lines.append('    PRIMARY KEY ({})'.format(', '.join(pk)))
        out.append(f'CREATE TABLE {t} (\n' + ',\n'.join(lines) + '\n);')
    return '\n\n'.join(out) + '\n'

def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'w') as f:
        f.write(text)

def main():
    # spark127: SQLSolver's own Spark suite becomes a shared benchmark
    if os.path.isdir('benchmarks/native_spark'):
        shutil.move('benchmarks/native_spark', 'benchmarks/spark127')
    ddl = open('benchmarks/spark127/schema.sql').read()
    q1 = open('benchmarks/spark127/sql1.sql').read().rstrip('\n').split('\n')
    q2 = open('benchmarks/spark127/sql2.sql').read().rstrip('\n').split('\n')
    tables, notnull, pks, fks = parse_ddl(ddl)
    constraints = [{'not_null': ref(t, c)} for t, c in notnull]
    constraints += [{'primary': [ref(t, c) for t, c in pk]} for pk in pks]
    constraints += [{'foreign': [ref(*a), ref(*b)]} for a, b in fks]
    lines = []
    for i, (a, b) in enumerate(zip(q1, q2)):
        a, b = a.strip().rstrip(';'), b.strip().rstrip(';')
        lines.append(json.dumps({'benchmark': 'spark127', 'index': i, 'name': f'spark127_{i:03d}',
                                 'schema': tables, 'constraint': constraints, 'pair': [a, b]}))
        write(f'benchmarks-qed/spark127/spark127_{i:03d}.sql', qed_ddl(ddl).strip() + '\n\n' + a + ';\n\n' + b + ';\n')
    write('benchmarks-verieql/spark127.jsonlines', '\n'.join(lines) + '\n')

    # literature64: VeriEQL's own Literature suite becomes a shared benchmark
    if os.path.exists('benchmarks-verieql/native_literature.jsonlines'):
        shutil.move('benchmarks-verieql/native_literature.jsonlines', 'benchmarks-verieql/literature64.jsonlines')
    pairs = [json.loads(l) for l in open('benchmarks-verieql/literature64.jsonlines')]
    s1, s2 = [], []
    for i, p in enumerate(pairs):
        a, b = p['pair'][0].strip().rstrip(';'), p['pair'][1].strip().rstrip(';')
        s1.append(' '.join(a.split()))      # one query per line, as SQLSolver reads them
        s2.append(' '.join(b.split()))
        d = ddl_from_verieql(p['schema'], p.get('constraint'))
        write(f'benchmarks/literature64/schemas/literature64_{i:03d}.sql', d)
        write(f'benchmarks-qed/literature64/literature64_{i:03d}.sql', qed_ddl(d).strip() + '\n\n' + a + ';\n\n' + b + ';\n')
    write('benchmarks/literature64/sql1.sql', '\n'.join(s1) + '\n')
    write('benchmarks/literature64/sql2.sql', '\n'.join(s2) + '\n')
    write('benchmarks/literature64/schema.sql', '-- one schema per pair: see schemas/\n')
    print('spark127:', len(q1), 'pairs;', 'literature64:', len(pairs), 'pairs')

if __name__ == '__main__' and len(__import__('sys').argv) > 1 and __import__('sys').argv[1] == 'fix-qed':
    fix_qed_files()
elif __name__ == '__main__':
    main()
