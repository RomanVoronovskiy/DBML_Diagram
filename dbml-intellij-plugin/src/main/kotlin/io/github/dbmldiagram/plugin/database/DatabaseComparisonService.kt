package io.github.dbmldiagram.plugin.database

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.*
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import io.github.dbmldiagram.core.database.*
import io.github.dbmldiagram.core.model.DbmlSchema
import io.github.dbmldiagram.core.parser.TolerantDbmlParser
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Connection details belong to this file's active session, not the last-used global profile.
 * The password is only retained in memory here; this object is never persisted or logged.
 */
internal class DatabaseComparisonConnection(config: PostgresConnectionState, private val password: String) {
    private val config=config.copy()
    fun read(schema: DbmlSchema, checkCanceled: () -> Unit): DatabaseSnapshot {
        val selectedSchemas=schema.tables.map { it.schema ?: config.schema }.toSet()+config.schema
        checkCanceled()
        return PostgresConnections.open(config,password).use { connection ->
            PostgresCatalogReader().read(connection,selectedSchemas,checkCanceled)
        }
    }
}

internal data class DatabaseComparisonSession(val snapshot: DatabaseSnapshot,val defaultSchema: String,val label: String,
    val connection: DatabaseComparisonConnection?=null)

@Service(Service.Level.PROJECT)
internal class DatabaseComparisonService(private val project: Project) : Disposable {
    private val sessions=ConcurrentHashMap<String,DatabaseComparisonSession>()
    private val revisions=ConcurrentHashMap<String,AtomicLong>()
    private val listeners=CopyOnWriteArrayList<() -> Unit>()
    fun session(file: VirtualFile): DatabaseComparisonSession? = sessions[file.url]
    fun comparison(file: VirtualFile,schema: DbmlSchema): SchemaComparison? = session(file)?.let { PostgresSchemaDiff().compare(schema,it.snapshot,it.defaultSchema) }
    fun subscribe(parent: Disposable, listener: () -> Unit) { listeners+=listener;Disposer.register(parent,Disposable { listeners-=listener }) }
    internal fun publish(file: VirtualFile,session: DatabaseComparisonSession) { sessions[file.url]=session;notify(file) }
    fun disconnect(file: VirtualFile) { revisions.computeIfAbsent(file.url) { AtomicLong() }.incrementAndGet();sessions.remove(file.url);notify(file) }
    private fun notify(file: VirtualFile) {
        if(project.isDisposed) return
        PsiManager.getInstance(project).findFile(file)?.let { DaemonCodeAnalyzer.getInstance(project).restart(it) }
        listeners.forEach { it() }
    }
    fun connectAndCompare(file: VirtualFile) {
        val document=FileDocumentManager.getInstance().getDocument(file) ?: return
        val text=document.immutableCharSequence.toString()
        val parsed=TolerantDbmlParser().parse(text)
        if(parsed.hasErrors || parsed.schema==null) { Messages.showErrorDialog(project,"Fix DBML errors before database comparison.","Compare PostgreSQL");return }
        val dialog=PostgresConnectionDialog(project)
        if(!dialog.showAndGet()) return
        val (config,password)=dialog.connection()
        val source=parsed.schema!!
        val connection=DatabaseComparisonConnection(config,password)
        val revision=revisions.computeIfAbsent(file.url) { AtomicLong() }.incrementAndGet()
        sessions.remove(file.url);notify(file)
        ProgressManager.getInstance().run(object : Task.Backgroundable(project,"Read PostgreSQL schema",true) {
            private var result: DatabaseSnapshot?=null
            private var failure: String?=null
            override fun run(indicator: ProgressIndicator) {
                try {
                    result=connection.read(source,indicator::checkCanceled)
                } catch(canceled: ProcessCanceledException) { throw canceled }
                catch(error: Exception) { failure=catalogFailure(error) }
            }
            override fun onSuccess() {
                if(project.isDisposed || !file.isValid || revisions[file.url]?.get()!=revision) return
                failure?.let { Messages.showErrorDialog(project,it,"Compare PostgreSQL");return }
                val snapshot=result ?: return
                publish(file,DatabaseComparisonSession(snapshot,config.schema,"${config.host}:${config.port}/${config.database}",connection))
                showDifferences(file)
            }
        })
    }
    fun showDifferences(file: VirtualFile) {
        val session=session(file)
        if(session==null) { Messages.showInfoMessage(project,"Use Compare DB to read a PostgreSQL schema first.","Database differences");return }
        val document=FileDocumentManager.getInstance().getDocument(file) ?: return
        val text=document.immutableCharSequence.toString()
        val result=TolerantDbmlParser().parse(text)
        if(result.hasErrors || result.schema==null) { Messages.showErrorDialog(project,"Fix DBML errors before generating a migration.","Database differences");return }
        val comparison=PostgresSchemaDiff().compare(result.schema!!,session.snapshot,session.defaultSchema)
        DatabaseDifferencesDialog(project,file,text,session,comparison) { expected ->
            refresh(file,text,expected)
        }.show()
    }
    /** Re-read with the exact connection used for the displayed snapshot. Never publish a failed,
     * canceled or superseded read, and never permit SQL export on those outcomes.
     */
    private fun refresh(file: VirtualFile, sourceText: String, expected: DatabaseComparisonSession):
        Pair<DatabaseComparisonSession,SchemaComparison>? {
        fun isCurrent() = !project.isDisposed && file.isValid && session(file) === expected &&
            FileDocumentManager.getInstance().getDocument(file)?.immutableCharSequence?.toString()==sourceText
        fun changed(): Nothing? {
            Messages.showErrorDialog(project,"DBML or the comparison session changed. Reopen the differences before exporting.","Refresh comparison")
            return null
        }
        if(!isCurrent()) return changed()
        val connection=expected.connection ?: run {
            Messages.showErrorDialog(project,"Use Compare DB to reconnect before refreshing.","Refresh comparison")
            return null
        }
        val parsed=TolerantDbmlParser().parse(sourceText)
        val schema=parsed.schema
        if(parsed.hasErrors || schema==null) {
            Messages.showErrorDialog(project,"Fix DBML errors before generating a migration.","Refresh comparison")
            return null
        }
        var update: Pair<DatabaseComparisonSession,SchemaComparison>?=null
        var failure: String?=null
        val completed=ProgressManager.getInstance().runProcessWithProgressSynchronously(Runnable {
            try {
                val snapshot=connection.read(schema) { ProgressManager.checkCanceled() }
                val comparison=PostgresSchemaDiff().compare(schema,snapshot,expected.defaultSchema)
                ProgressManager.checkCanceled()
                update=expected.copy(snapshot=snapshot) to comparison
            } catch(canceled: ProcessCanceledException) { throw canceled }
            catch(error: Exception) { failure=catalogFailure(error) }
        },"Refresh PostgreSQL schema",true,project)
        if(!completed) return null
        if(!isCurrent()) return changed()
        failure?.let { Messages.showErrorDialog(project,it,"Refresh comparison");return null }
        val refreshed=update ?: return null
        publish(file,refreshed.first)
        return refreshed
    }
    private fun catalogFailure(error: Exception) = if(error is java.sql.SQLException)
        "Cannot read PostgreSQL catalog (SQLSTATE ${error.sqlState ?: "unknown"}). Check host, database, credentials, schema permissions and SSL mode."
        else error.message ?: "Cannot read PostgreSQL catalog."

    override fun dispose() { sessions.clear();listeners.clear();revisions.values.forEach { it.incrementAndGet() } }
    companion object { fun get(project: Project)=project.service<DatabaseComparisonService>() }
}
