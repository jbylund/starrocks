// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and

package com.starrocks.pg.sql.ast;

import com.google.common.collect.Maps;
import com.starrocks.pg.sql.parse.PgQueryNative;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.sql.ast.CTERelation;
import com.starrocks.sql.ast.ColWithComment;
import com.starrocks.sql.ast.ColumnAssignment;
import com.starrocks.sql.ast.ColumnDef;
import com.starrocks.sql.ast.CreateTableAsSelectStmt;
import com.starrocks.sql.ast.CreateTableStmt;
import com.starrocks.sql.ast.CreateViewStmt;
import com.starrocks.sql.ast.DeleteStmt;
import com.starrocks.sql.ast.DropTableStmt;
import com.starrocks.sql.ast.HashDistributionDesc;
import com.starrocks.sql.ast.InsertStmt;
import com.starrocks.sql.ast.KeysDesc;
import com.starrocks.sql.ast.KeysType;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.QueryRelation;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.TableRef;
import com.starrocks.sql.ast.UpdateStmt;
import com.starrocks.sql.ast.expression.BoolLiteral;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.LiteralExpr;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.ast.expression.TypeDef;
import com.starrocks.sql.parser.NodePosition;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Builds statements: SELECT, INSERT, UPDATE, DELETE, CREATE TABLE [AS], CREATE VIEW, DROP and EXPLAIN. Anything
 * else is refused with {@code 0A000}.
 */
final class PgStatementBuilder {
    private final PgBuildState st;

    PgStatementBuilder(PgBuildState st) {
        this.st = st;
    }

    /**
     * @param text the statement text; CREATE VIEW needs it to find where its query starts
     */
    StatementBase build(PgQuery.Node node, String text) {
        switch (node.getNodeCase()) {
            case SELECT_STMT:
                return st.queries.query(node.getSelectStmt());
            case INSERT_STMT:
                return insert(node.getInsertStmt());
            case UPDATE_STMT:
                return update(node.getUpdateStmt());
            case DELETE_STMT:
                return delete(node.getDeleteStmt());
            case CREATE_STMT:
                return createTable(node.getCreateStmt());
            case CREATE_TABLE_AS_STMT:
                return createTableAs(node.getCreateTableAsStmt());
            case VIEW_STMT:
                return createView(node.getViewStmt(), text);
            case DROP_STMT:
                return drop(node.getDropStmt());
            case CREATE_SCHEMA_STMT:
                return createSchema(node.getCreateSchemaStmt());
            case EXPLAIN_STMT:
                return explain(node.getExplainStmt(), text);
            default:
                throw PgParsingException.unsupported(PgStatementNames.of(node));
        }
    }

    private static TableRef tableRef(PgQuery.RangeVar rv) {
        List<String> parts = new ArrayList<>(3);
        if (!rv.getCatalogname().isEmpty()) {
            parts.add(rv.getCatalogname());
        }
        if (!rv.getSchemaname().isEmpty()) {
            parts.add(rv.getSchemaname());
        }
        parts.add(rv.getRelname());
        return new TableRef(QualifiedName.of(parts), null, NodePosition.ZERO);
    }

    private static void rejectReturning(PgQuery.ReturningClause returning) {
        if (returning.getExprsCount() > 0) {
            throw PgParsingException.unsupported("RETURNING");
        }
    }

    private static void rejectAlias(PgQuery.RangeVar rv) {
        if (rv.hasAlias()) {
            throw PgParsingException.unsupported("an alias on the target table of INSERT, UPDATE or DELETE");
        }
    }

    private List<CTERelation> ctes(boolean has, PgQuery.WithClause with) {
        return has ? st.queries.ctes(with) : null;
    }

    // ------------------------------------------------------------------------------------------------ DML

    private StatementBase insert(PgQuery.InsertStmt s) {
        rejectReturning(s.getReturningClause());
        if (s.hasOnConflictClause() && s.getOnConflictClause().getAction() == PgQuery.OnConflictAction.ONCONFLICT_NOTHING) {
            throw PgParsingException.unsupported("ON CONFLICT DO NOTHING");
        }
        // ON CONFLICT DO UPDATE becomes a plain INSERT: StarRocks primary key tables already upsert
        if (!s.hasSelectStmt()) {
            throw PgParsingException.unsupported("INSERT ... DEFAULT VALUES");
        }
        QueryRelation query = st.queries.relation(s.getSelectStmt().getSelectStmt());
        if (s.hasWithClause()) {
            st.queries.ctes(s.getWithClause()).forEach(query::addCTERelation);
        }
        List<String> columns = null;
        if (s.getColsCount() > 0) {
            columns = new ArrayList<>();
            for (PgQuery.Node c : s.getColsList()) {
                if (c.getResTarget().getIndirectionCount() > 0) {
                    throw PgParsingException.unsupported("INSERT into a column subfield");
                }
                columns.add(c.getResTarget().getName());
            }
        }
        return new InsertStmt(tableRef(s.getRelation()), null, null, columns, new QueryStatement(query), false,
                new HashMap<>(), NodePosition.ZERO);
    }

    private StatementBase update(PgQuery.UpdateStmt s) {
        rejectReturning(s.getReturningClause());
        rejectAlias(s.getRelation());
        List<ColumnAssignment> assignments = new ArrayList<>();
        for (PgQuery.Node t : s.getTargetListList()) {
            PgQuery.ResTarget rt = t.getResTarget();
            if (rt.getIndirectionCount() > 0) {
                throw PgParsingException.unsupported("UPDATE of a column subfield");
            }
            assignments.add(new ColumnAssignment(rt.getName(), st.exprs.build(rt.getVal())));
        }
        List<Relation> from = null;
        if (s.getFromClauseCount() > 0) {
            from = new ArrayList<>();
            for (PgQuery.Node f : s.getFromClauseList()) {
                from.add(st.queries.fromItem(f));
            }
        }
        Expr where = s.hasWhereClause() ? st.exprs.build(s.getWhereClause()) : null;
        return new UpdateStmt(tableRef(s.getRelation()), assignments, from, where,
                ctes(s.hasWithClause(), s.getWithClause()), null, NodePosition.ZERO);
    }

    private StatementBase delete(PgQuery.DeleteStmt s) {
        rejectReturning(s.getReturningClause());
        rejectAlias(s.getRelation());
        List<Relation> using = null;
        if (s.getUsingClauseCount() > 0) {
            using = new ArrayList<>();
            for (PgQuery.Node f : s.getUsingClauseList()) {
                using.add(st.queries.fromItem(f));
            }
        }
        Expr where = s.hasWhereClause() ? st.exprs.build(s.getWhereClause()) : null;
        return new DeleteStmt(tableRef(s.getRelation()), null, using, where,
                ctes(s.hasWithClause(), s.getWithClause()), null, NodePosition.ZERO);
    }

    // ------------------------------------------------------------------------------------------------ DDL

    private StatementBase createTable(PgQuery.CreateStmt s) {
        if (s.getRelation().getRelpersistence().equals("t")) {
            throw PgParsingException.unsupported("TEMPORARY tables");
        }
        if (s.getInhRelationsCount() > 0 || s.hasPartspec() || s.hasPartbound() || s.hasOfTypename()) {
            throw PgParsingException.unsupported("inheritance, partitioning and typed tables");
        }
        List<ColumnDef> columns = new ArrayList<>();
        Set<String> primaryKey = new LinkedHashSet<>();
        for (PgQuery.Node elt : s.getTableEltsList()) {
            switch (elt.getNodeCase()) {
                case COLUMN_DEF:
                    columns.add(column(elt.getColumnDef(), primaryKey));
                    break;
                case CONSTRAINT:
                    tableConstraint(elt.getConstraint(), primaryKey);
                    break;
                default:
                    throw PgParsingException.unsupported("CREATE TABLE ... " + PgStatementNames.of(elt));
            }
        }
        KeysDesc keys = null;
        HashDistributionDesc distribution = null;
        if (!primaryKey.isEmpty()) {
            List<String> keyColumns = new ArrayList<>(primaryKey);
            keys = new KeysDesc(KeysType.PRIMARY_KEYS, keyColumns);
            distribution = new HashDistributionDesc(0, new ArrayList<>(keyColumns));
            // key columns are never NULL
            for (ColumnDef c : columns) {
                if (primaryKey.contains(c.getName())) {
                    c.setAllowNull(false);
                }
            }
        }
        return new CreateTableStmt(s.getIfNotExists(), false, tableRef(s.getRelation()), columns, "", keys, null,
                distribution, null, null, null);
    }

    private ColumnDef column(PgQuery.ColumnDef c, Set<String> primaryKey) {
        String typeName = PgTypeMapper.name(c.getTypeName());
        boolean serial = typeName.equals("serial") || typeName.equals("bigserial") || typeName.equals("smallserial");
        // a serial column is a BIGINT AUTO_INCREMENT: StarRocks allows auto increment on BIGINT only
        TypeDef type = serial ? new TypeDef(com.starrocks.type.IntegerType.BIGINT)
                : new TypeDef(PgTypeMapper.toType(c.getTypeName()));
        Boolean allowNull = c.getIsNotNull() || serial ? Boolean.FALSE : null;
        ColumnDef.DefaultValueDef defaultValue = ColumnDef.DefaultValueDef.NOT_SET;
        if (c.hasRawDefault()) {
            defaultValue = defaultValue(c.getRawDefault());
        }
        for (PgQuery.Node n : c.getConstraintsList()) {
            PgQuery.Constraint con = n.getConstraint();
            switch (con.getContype()) {
                case CONSTR_NOTNULL:
                    allowNull = Boolean.FALSE;
                    break;
                case CONSTR_NULL:
                    allowNull = Boolean.TRUE;
                    break;
                case CONSTR_DEFAULT:
                    defaultValue = defaultValue(con.getRawExpr());
                    break;
                case CONSTR_PRIMARY:
                    primaryKey.add(c.getColname());
                    break;
                case CONSTR_UNIQUE:
                case CONSTR_CHECK:
                case CONSTR_FOREIGN:
                    // StarRocks has no such constraints; they are accepted and not enforced (documented)
                    break;
                default:
                    throw PgParsingException.unsupported("the column constraint " + con.getContype());
            }
        }
        return new ColumnDef(c.getColname(), type, null, false, null, null, allowNull, defaultValue,
                serial ? Boolean.TRUE : null, null, "", NodePosition.ZERO);
    }

    private void tableConstraint(PgQuery.Constraint con, Set<String> primaryKey) {
        switch (con.getContype()) {
            case CONSTR_PRIMARY:
                primaryKey.addAll(PgExprBuilder.names(con.getKeysList()));
                break;
            case CONSTR_UNIQUE:
            case CONSTR_CHECK:
            case CONSTR_FOREIGN:
                break;
            default:
                throw PgParsingException.unsupported("this table constraint");
        }
    }

    /** StarRocks takes literal defaults as strings and CURRENT_TIMESTAMP as a function. */
    private ColumnDef.DefaultValueDef defaultValue(PgQuery.Node node) {
        Expr e = st.exprs.build(node);
        if (e instanceof NullLiteral) {
            return ColumnDef.DefaultValueDef.NULL_DEFAULT_VALUE;
        }
        if (e instanceof FunctionCallExpr fn) {
            String name = fn.getFunctionName().toLowerCase(Locale.ROOT);
            if (name.equals("now") || name.equals("current_timestamp")) {
                return new ColumnDef.DefaultValueDef(true, false, new FunctionCallExpr("current_timestamp", new ArrayList<>()));
            }
            throw PgParsingException.unsupported("the default value " + name + "()");
        }
        if (e instanceof StringLiteral) {
            return new ColumnDef.DefaultValueDef(true, e);
        }
        if (e instanceof BoolLiteral b) {
            return new ColumnDef.DefaultValueDef(true, new StringLiteral(b.getValue() ? "1" : "0"));
        }
        if (e instanceof LiteralExpr literal) {
            return new ColumnDef.DefaultValueDef(true, new StringLiteral(literal.getStringValue()));
        }
        throw PgParsingException.unsupported("a default value that is not a constant");
    }

    private StatementBase createTableAs(PgQuery.CreateTableAsStmt s) {
        if (s.getObjtype() != PgQuery.ObjectType.OBJECT_TABLE) {
            throw PgParsingException.unsupported("CREATE " + PgStatementNames.of(s.getObjtype()) + " AS");
        }
        PgQuery.IntoClause into = s.getInto();
        if (into.getSkipData()) {
            throw PgParsingException.unsupported("CREATE TABLE AS ... WITH NO DATA");
        }
        if (into.getRel().getRelpersistence().equals("t")) {
            throw PgParsingException.unsupported("TEMPORARY tables");
        }
        QueryStatement query = st.queries.query(s.getQuery().getSelectStmt());
        CreateTableStmt create = new CreateTableStmt(s.getIfNotExists(), false, tableRef(into.getRel()), null, "",
                null, null, null, null, null, null);
        List<String> columnNames = into.getColNamesCount() == 0 ? null : PgExprBuilder.names(into.getColNamesList());
        return new CreateTableAsSelectStmt(create, columnNames, query);
    }

    private StatementBase createView(PgQuery.ViewStmt s, String text) {
        if (s.getWithCheckOption() != PgQuery.ViewCheckOption.NO_CHECK_OPTION
                && s.getWithCheckOption() != PgQuery.ViewCheckOption.VIEW_CHECK_OPTION_UNDEFINED) {
            throw PgParsingException.unsupported("WITH CHECK OPTION");
        }
        if (s.getView().getRelpersistence().equals("t")) {
            throw PgParsingException.unsupported("TEMPORARY views");
        }
        QueryStatement query = st.queries.query(s.getQuery().getSelectStmt());
        List<ColWithComment> columns = null;
        if (s.getAliasesCount() > 0) {
            columns = new ArrayList<>();
            for (String name : PgExprBuilder.names(s.getAliasesList())) {
                columns.add(new ColWithComment(name, null, NodePosition.ZERO));
            }
        }
        CreateViewStmt view = new CreateViewStmt(false, s.getReplace(), tableRef(s.getView()), columns, null, false,
                false, query, NodePosition.ZERO, Maps.newHashMap());
        int[] range = viewQueryRange(text);
        view.setQueryStartIndex(range[0]);
        view.setQueryStopIndex(range[1]);
        return view;
    }

    /**
     * The character range of the view's query in the statement text: from the first {@code AS} outside parentheses
     * to the end, without a trailing semicolon. StarRocks stores that slice as the view's original definition.
     */
    static int[] viewQueryRange(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int startByte = -1;
        try {
            int depth = 0;
            for (PgQuery.ScanToken t : PgQueryNative.scan(bytes).getTokensList()) {
                if (t.getToken() == PgQuery.Token.AS && depth == 0) {
                    startByte = t.getEnd();
                    break;
                }
                String piece = new String(bytes, t.getStart(), t.getEnd() - t.getStart(), StandardCharsets.UTF_8);
                if (piece.equals("(")) {
                    depth++;
                } else if (piece.equals(")")) {
                    depth--;
                }
            }
        } catch (RuntimeException | com.google.protobuf.InvalidProtocolBufferException e) {
            throw PgParsingException.of("42601", "cannot locate the view query: " + e.getMessage());
        }
        if (startByte < 0) {
            throw PgParsingException.of("42601", "cannot locate the view query");
        }
        int start = new String(bytes, 0, startByte, StandardCharsets.UTF_8).length();
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        int stop = text.length();
        while (stop > start && (Character.isWhitespace(text.charAt(stop - 1)) || text.charAt(stop - 1) == ';')) {
            stop--;
        }
        return new int[] {start, stop};
    }

    /** A PG schema is a StarRocks database: {@code CREATE SCHEMA [IF NOT EXISTS] name}. */
    private static StatementBase createSchema(PgQuery.CreateSchemaStmt s) {
        if (s.hasAuthrole()) {
            throw PgParsingException.unsupported("CREATE SCHEMA ... AUTHORIZATION");
        }
        if (s.getSchemaEltsCount() > 0) {
            throw PgParsingException.unsupported("schema elements inside CREATE SCHEMA");
        }
        if (s.getSchemaname().isEmpty()) {
            throw PgParsingException.unsupported("CREATE SCHEMA without a name");
        }
        return new com.starrocks.sql.ast.CreateDbStmt(s.getIfNotExists(), s.getSchemaname());
    }

    /**
     * {@code DROP SCHEMA [IF EXISTS] name [CASCADE | RESTRICT]} is {@code DROP DATABASE}. StarRocks drops a database with its
     * tables, so RESTRICT (the PG default) does not fail on a non-empty schema; see the WS3 documented differences.
     */
    private static StatementBase dropSchema(PgQuery.DropStmt s) {
        if (s.getObjectsCount() != 1 || !s.getObjects(0).hasString()) {
            throw PgParsingException.unsupported("DROP SCHEMA of several schemas in one statement");
        }
        return new com.starrocks.sql.ast.DropDbStmt(s.getMissingOk(), s.getObjects(0).getString().getSval(), false);
    }

    private StatementBase drop(PgQuery.DropStmt s) {
        if (s.getRemoveType() == PgQuery.ObjectType.OBJECT_SCHEMA) {
            return dropSchema(s);
        }
        boolean view;
        switch (s.getRemoveType()) {
            case OBJECT_TABLE:
                view = false;
                break;
            case OBJECT_VIEW:
                view = true;
                break;
            default:
                throw PgParsingException.unsupported("DROP " + PgStatementNames.of(s.getRemoveType()));
        }
        if (s.getObjectsCount() != 1) {
            throw PgParsingException.unsupported("DROP of several objects in one statement");
        }
        List<String> parts = PgExprBuilder.names(s.getObjects(0).getList().getItemsList());
        TableRef ref = new TableRef(QualifiedName.of(parts), null, NodePosition.ZERO);
        return new DropTableStmt(s.getMissingOk(), ref, view, false, NodePosition.ZERO);
    }

    private StatementBase explain(PgQuery.ExplainStmt s, String text) {
        StatementBase.ExplainLevel level = StatementBase.ExplainLevel.NORMAL;
        for (PgQuery.Node o : s.getOptionsList()) {
            String name = o.getDefElem().getDefname().toLowerCase(Locale.ROOT);
            if (name.equals("analyze")) {
                level = StatementBase.ExplainLevel.ANALYZE;
            } else if (name.equals("verbose") && level != StatementBase.ExplainLevel.ANALYZE) {
                level = StatementBase.ExplainLevel.VERBOSE;
            } else if (name.equals("costs") && level == StatementBase.ExplainLevel.NORMAL) {
                level = StatementBase.ExplainLevel.COSTS;
            }
        }
        StatementBase inner = build(s.getQuery(), text);
        if (inner instanceof QueryStatement || inner instanceof InsertStmt) {
            inner.setIsExplain(true, level);
            return inner;
        }
        throw PgParsingException.unsupported("EXPLAIN of this statement");
    }

    static Expr intLiteral(long v) {
        return new IntLiteral(v);
    }
}
