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

package com.starrocks.pg.sql;

import com.starrocks.pg.api.Kind;
import com.starrocks.pg.api.PgCommandTag;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.sql.ast.PgStatementNames;
import com.starrocks.pg.sql.proto.PgQuery;

/**
 * Decides, from a PG statement's parse tree, whether it runs on the FE ({@link Kind#EXECUTE}) or inside the
 * session ({@link Kind#LOCAL}), and what its command tag is. Statements PG has but fe-pg never supports are
 * refused here with {@code 0A000}.
 */
final class PgStatementClassifier {
    /** The classification of one statement. */
    record Result(Kind kind, PgCommandTag tag) {
    }

    private static final PgCommandTag START_TRANSACTION = PgCommandTag.of("START TRANSACTION");
    private static final PgCommandTag RESET = PgCommandTag.of("RESET");
    private static final PgCommandTag EXPLAIN = PgCommandTag.of("EXPLAIN");
    private static final PgCommandTag DEALLOCATE_ALL = PgCommandTag.of("DEALLOCATE ALL");

    private PgStatementClassifier() {
    }

    static Result classify(PgQuery.Node node) throws PgSqlException {
        switch (node.getNodeCase()) {
            case SELECT_STMT:
                if (node.getSelectStmt().hasIntoClause()) {
                    throw unsupported("SELECT INTO");
                }
                return execute(PgCommandTag.SELECT);
            case INSERT_STMT:
                return execute(PgCommandTag.INSERT);
            case UPDATE_STMT:
                return execute(PgCommandTag.UPDATE);
            case DELETE_STMT:
                return execute(PgCommandTag.DELETE);
            case CREATE_STMT:
                return execute(PgCommandTag.CREATE_TABLE);
            case VIEW_STMT:
                return execute(PgCommandTag.CREATE_VIEW);
            case CREATE_TABLE_AS_STMT:
                // PG reports "SELECT n" for CREATE TABLE AS
                return execute(PgCommandTag.SELECT);
            case DROP_STMT:
                return execute(dropTag(node.getDropStmt().getRemoveType()));
            case EXPLAIN_STMT:
                return execute(EXPLAIN);
            case VARIABLE_SET_STMT:
                PgQuery.VariableSetKind kind = node.getVariableSetStmt().getKind();
                boolean reset = kind == PgQuery.VariableSetKind.VAR_RESET || kind == PgQuery.VariableSetKind.VAR_RESET_ALL;
                return local(reset ? RESET : PgCommandTag.SET);
            case VARIABLE_SHOW_STMT:
                return local(PgCommandTag.SHOW);
            case TRANSACTION_STMT:
                return transaction(node.getTransactionStmt());
            case DISCARD_STMT:
                return local(discardTag(node.getDiscardStmt().getTarget()));
            case DEALLOCATE_STMT:
                return local(node.getDeallocateStmt().getIsall() ? DEALLOCATE_ALL : PgCommandTag.DEALLOCATE);
            case DECLARE_CURSOR_STMT:
                return local(PgCommandTag.of("DECLARE CURSOR"));
            case FETCH_STMT:
                return local(node.getFetchStmt().getIsmove() ? PgCommandTag.of("MOVE", PgCommandTag.CountStyle.ROWS)
                        : PgCommandTag.of("FETCH", PgCommandTag.CountStyle.ROWS));
            case CLOSE_PORTAL_STMT:
                return local(PgCommandTag.of("CLOSE CURSOR"));
            case LISTEN_STMT:
            case UNLISTEN_STMT:
            case NOTIFY_STMT:
            case COPY_STMT:
                throw unsupported(PgStatementNames.of(node));
            default:
                // Not a statement fe-pg translates, but the parser decides: it raises 0A000 with a precise message.
                return execute(PgCommandTag.of(PgStatementNames.of(node)));
        }
    }

    private static Result transaction(PgQuery.TransactionStmt stmt) throws PgSqlException {
        switch (stmt.getKind()) {
            case TRANS_STMT_BEGIN:
                return local(PgCommandTag.BEGIN);
            case TRANS_STMT_START:
                return local(START_TRANSACTION);
            case TRANS_STMT_COMMIT:
                return local(PgCommandTag.COMMIT);
            case TRANS_STMT_ROLLBACK:
                return local(PgCommandTag.ROLLBACK);
            case TRANS_STMT_SAVEPOINT:
                return local(PgCommandTag.of("SAVEPOINT"));
            case TRANS_STMT_RELEASE:
                return local(PgCommandTag.of("RELEASE"));
            case TRANS_STMT_ROLLBACK_TO:
                return local(PgCommandTag.ROLLBACK);
            default:
                throw unsupported("two-phase commit");
        }
    }

    private static PgCommandTag dropTag(PgQuery.ObjectType type) {
        switch (type) {
            case OBJECT_TABLE:
                return PgCommandTag.DROP_TABLE;
            default:
                return PgCommandTag.of("DROP " + PgStatementNames.of(type));
        }
    }

    private static PgCommandTag discardTag(PgQuery.DiscardMode mode) {
        switch (mode) {
            case DISCARD_PLANS:
                return PgCommandTag.of("DISCARD PLANS");
            case DISCARD_SEQUENCES:
                return PgCommandTag.of("DISCARD SEQUENCES");
            case DISCARD_TEMP:
                return PgCommandTag.of("DISCARD TEMP");
            default:
                return PgCommandTag.DISCARD_ALL;
        }
    }

    static PgSqlException unsupported(String what) {
        return new PgSqlException("0A000", what + " is not supported");
    }

    private static Result execute(PgCommandTag tag) {
        return new Result(Kind.EXECUTE, tag);
    }

    private static Result local(PgCommandTag tag) {
        return new Result(Kind.LOCAL, tag);
    }
}
