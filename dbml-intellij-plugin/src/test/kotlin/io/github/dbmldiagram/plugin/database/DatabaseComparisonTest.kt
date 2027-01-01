package io.github.dbmldiagram.plugin.database

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.dbmldiagram.core.database.*
import io.github.dbmldiagram.core.parser.TolerantDbmlParser
import io.github.dbmldiagram.plugin.language.DbmlAnnotationInput
import io.github.dbmldiagram.plugin.language.DbmlExternalAnnotator

class DatabaseComparisonTest : BasePlatformTestCase() {
    private val source="""
        Table users {
          id bigint [pk]
          email varchar(255)
        }
    """.trimIndent()
    fun testDatabaseWarningsHighlightActualColumnAndClearAfterRefreshAndDisconnect() {
        val file=myFixture.configureByText("database-drift.dbml",source).virtualFile
        val service=DatabaseComparisonService.get(project)
        val existing=DatabaseTable(DatabaseName("public","users"),listOf(DatabaseColumn("id","bigint",false,null)),listOf(DatabaseKey("db_pk",listOf("id"),true)))
        try {
            service.publish(file,DatabaseComparisonSession(DatabaseSnapshot(setOf("public"),listOf(existing)),"public","synthetic"))
            val warnings=myFixture.doHighlighting().filter { it.severity==HighlightSeverity.WARNING && it.description.startsWith("Database drift:") }
            assertEquals(1,warnings.size)
            assertEquals("email varchar(255)",source.substring(warnings.single().startOffset,warnings.single().endOffset))
            service.publish(file,DatabaseComparisonSession(DatabaseSnapshot(setOf("public"),listOf(existing.copy(columns=existing.columns+DatabaseColumn("email","character varying(255)",true,null)))),"public","synthetic"))
            assertTrue(myFixture.doHighlighting().none { it.description?.startsWith("Database drift:")==true })
            service.disconnect(file)
            assertNull(service.session(file))
            assertTrue(myFixture.doHighlighting().none { it.description?.startsWith("Database drift:")==true })
        } finally { service.disconnect(file) }
    }
    fun testCachedSnapshotRecomparesEditedDbmlWithoutDatabaseCalls() {
        val snapshot=DatabaseSnapshot(setOf("public"),listOf(DatabaseTable(DatabaseName("public","users"),
            listOf(DatabaseColumn("id","bigint",false,null)),listOf(DatabaseKey("pk",listOf("id"),true)))))
        val annotator=DbmlExternalAnnotator()
        val warning=annotator.doAnnotate(DbmlAnnotationInput(source,snapshot))
        assertEquals(1,warning.size)
        assertEquals(3,warning.single().line)
        val fixed="Table users { id bigint [pk] }"
        assertEquals(emptyList<Any>(),annotator.doAnnotate(DbmlAnnotationInput(fixed,snapshot)))
        val noSnapshot=annotator.doAnnotate(DbmlAnnotationInput(source))
        assertEquals(emptyList<Any>(),noSnapshot)
    }
    fun testMigrationSelectionExcludesReviewOperationsAndCannotSelectDatabaseOnlyItems() {
        val schema=TolerantDbmlParser().parse(source).schema!!
        val actual=DatabaseSnapshot(setOf("public"),listOf(DatabaseTable(DatabaseName("public","users"),
            listOf(DatabaseColumn("id","integer",false,null),DatabaseColumn("legacy","text",true,null)),listOf(DatabaseKey("pk",listOf("id"),true)))))
        val comparison=PostgresSchemaDiff().compare(schema,actual)
        val model=MigrationSelection(comparison)
        val sql=model.sql()
        assertTrue(sql.contains("ADD COLUMN \"email\""))
        assertFalse(sql.contains(" TYPE "))
        val extra=comparison.differences.indexOfFirst { it.kind==SchemaDifferenceKind.DATABASE_ONLY }
        assertFalse(model.isCellEditable(extra,0))
        model.setValueAt(true,extra,0)
        assertFalse(model.getValueAt(extra,0) as Boolean)
        val type=comparison.differences.indexOfFirst { it.message.startsWith("Type differs") }
        model.setValueAt(true,type,0)
        assertTrue(model.sql().contains(" TYPE bigint"))
    }
    fun testRefreshReplacesStaleAddColumnAndKeepsOtherSelections() {
        val desired=TolerantDbmlParser().parse("""
            Table student {
              id bigint [pk]
              email varchar(255)
              phone varchar(20)
              city text
            }
        """.trimIndent()).schema!!
        val table=DatabaseTable(DatabaseName("public","student"),listOf(DatabaseColumn("id","bigint",false,null)),
            listOf(DatabaseKey("pk",listOf("id"),true)))
        val before=DatabaseSnapshot(setOf("public"),listOf(table),capturedAtMillis=1000)
        val planner=PostgresSchemaDiff()
        val initial=planner.compare(desired,before)
        val model=MigrationSelection(initial)
        model.setValueAt(false,initial.differences.indexOfFirst { it.column=="phone" },0)
        assertTrue(model.sql().contains("ADD COLUMN \"email\""))
        val after=before.copy(tables=listOf(table.copy(columns=table.columns+DatabaseColumn("email","text",true,null))),
            capturedAtMillis=2000)
        val refreshed=planner.compare(desired,after)
        model.refresh(refreshed)
        fun included(column: String) = model.getValueAt(refreshed.differences.indexOfFirst { it.column==column },0) as Boolean
        val email=refreshed.differences.single { it.column=="email" }
        assertEquals(SchemaDifferenceKind.CHANGED,email.kind)
        assertTrue(email.requiresReview)
        assertTrue(email.message.contains("DB: text; DBML: varchar(255)"))
        assertFalse(included("email"))
        assertFalse(included("phone"))
        assertTrue(included("city"))
        assertTrue(model.sql().contains("ADD COLUMN \"city\""))
        assertTrue(model.sql().contains("Catalog snapshot epoch millis: 2000"))
        assertFalse(model.sql().contains("ADD COLUMN \"email\""))
        assertFalse(model.sql().contains("ALTER COLUMN \"email\""))
        model.setValueAt(true,refreshed.differences.indexOfFirst { it.column=="email" },0)
        assertTrue(model.sql().contains("ALTER COLUMN \"email\" TYPE varchar(255)"))
        assertTrue(model.sql().contains("-- REVIEW:"))
        // Timestamp-only refresh must not reset an explicitly selected REVIEW operation.
        model.refresh(planner.compare(desired,after.copy(capturedAtMillis=3000)))
        assertTrue(included("email"))
        assertFalse(included("phone"))
        assertTrue(included("city"))
        // A colleague adds the desired type: the obsolete operation disappears entirely.
        val matching=after.copy(tables=listOf(table.copy(columns=table.columns+DatabaseColumn("email","character varying(255)",true,null))))
        val converged=planner.compare(desired,matching)
        model.refresh(converged)
        assertTrue(converged.differences.none { it.column=="email" })
        assertFalse(model.sql().contains("email"))
    }

    fun testRefreshDoesNotPreserveSelectionWithChangedPrerequisite() {
        val prerequisite=SchemaDifference("column",SchemaDifferenceKind.MISSING,"student.email","missing",sql="ADD email;")
        val dependent=SchemaDifference("index",SchemaDifferenceKind.MISSING,"student.email_idx","missing",sql="CREATE INDEX email_idx;",dependencies=setOf("column"))
        val independent=SchemaDifference("phone",SchemaDifferenceKind.MISSING,"student.phone","missing",sql="ADD phone;")
        val model=MigrationSelection(SchemaComparison(listOf(prerequisite,dependent,independent),1000))
        val changed=prerequisite.copy(kind=SchemaDifferenceKind.CHANGED,message="type differs",sql="ALTER email;",requiresReview=true)
        model.refresh(SchemaComparison(listOf(changed,dependent,independent),2000))
        assertFalse(model.getValueAt(0,0) as Boolean)
        assertFalse(model.getValueAt(1,0) as Boolean)
        assertTrue(model.getValueAt(2,0) as Boolean)
        assertFalse(model.sql().contains("ALTER email;"))
        assertFalse(model.sql().contains("CREATE INDEX email_idx;"))
    }
}
