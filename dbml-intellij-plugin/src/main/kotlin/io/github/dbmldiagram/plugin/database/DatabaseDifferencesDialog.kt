package io.github.dbmldiagram.plugin.database

import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ui.JBUI
import io.github.dbmldiagram.core.database.SchemaComparison
import java.awt.BorderLayout
import java.awt.Dimension
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class MigrationSelection(private var comparison: SchemaComparison) : AbstractTableModel() {
    private val selected=comparison.differences.filter { it.sql!=null && !it.requiresReview }.map { it.id }.toMutableSet()
    override fun getRowCount()=comparison.differences.size
    override fun getColumnCount()=4
    override fun getColumnName(column: Int)=listOf("Include","Status","Object","Difference")[column]
    override fun getColumnClass(column: Int): Class<*> = if(column==0) java.lang.Boolean::class.java else String::class.java
    override fun isCellEditable(row: Int,column: Int)=column==0 && comparison.differences[row].sql!=null
    override fun getValueAt(row: Int,column: Int): Any {
        val change=comparison.differences[row]
        return when(column) { 0 -> change.id in selected; 1 -> change.kind.name + if(change.requiresReview) " / REVIEW" else if(change.sql==null) " / MANUAL" else "";
            2 -> change.objectName; else -> change.message }
    }
    override fun setValueAt(value: Any?,row: Int,column: Int) {
        if(!isCellEditable(row,column)) return
        val change=comparison.differences[row]
        if(value==true) selected+=change.id else selected-=change.id
        fireTableRowsUpdated(row,row)
    }
    /** Stable IDs alone are insufficient: the actual definition, generated SQL, review flag and
     * complete prerequisite plan must still match. Newly detected operations start unchecked.
     */
    fun refresh(next: SchemaComparison) {
        val previousById=comparison.differences.associateBy { it.id }
        val nextById=next.differences.associateBy { it.id }
        val unchanged=mutableMapOf<String,Boolean>()
        val visiting=mutableSetOf<String>()
        fun isUnchanged(id: String): Boolean {
            unchanged[id]?.let { return it }
            val previous=previousById[id] ?: return false
            if(previous!=nextById[id] || !visiting.add(id)) return false
            val result=previous.dependencies.all(::isUnchanged)
            visiting.remove(id)
            unchanged[id]=result
            return result
        }
        selected.retainAll(selected.filter(::isUnchanged).toSet())
        comparison=next
        fireTableDataChanged()
    }
    fun sql() = comparison.migration(selected.toSet())
}

internal class DatabaseDifferencesDialog(private val project: Project,private val file: VirtualFile,
    private val sourceText: String,private var session: DatabaseComparisonSession,comparison: SchemaComparison,
    private val refreshComparison: (DatabaseComparisonSession) -> Pair<DatabaseComparisonSession,SchemaComparison>?) : DialogWrapper(project) {
    private val model=MigrationSelection(comparison)
    private var currentComparison=comparison
    private val sql=JTextArea().apply { isEditable=false;lineWrap=false;tabSize=2 }
    private val snapshotLabel=JLabel().apply { putClientProperty("html.disable",true) }
    private val statusLabel=JLabel(" ").apply { putClientProperty("html.disable",true) }
    private val table=JTable(model).apply {
        autoResizeMode=JTable.AUTO_RESIZE_LAST_COLUMN
        columnModel.getColumn(0).preferredWidth=55
        columnModel.getColumn(1).preferredWidth=150
        columnModel.getColumn(2).preferredWidth=220
        columnModel.getColumn(3).preferredWidth=550
        setDefaultRenderer(String::class.java,object : javax.swing.table.DefaultTableCellRenderer() {
            init { putClientProperty("html.disable",true) }
        })
    }
    init {
        title="PostgreSQL schema differences"
        setOKButtonText("Save migration SQL…")
        init()
        model.addTableModelListener { updateSql() }
        updateSnapshotLabel()
        updateSql()
    }
    private fun updateSnapshotLabel() {
        snapshotLabel.text="${currentComparison.differences.size} differences — ${session.label}; snapshot ${java.time.Instant.ofEpochMilli(session.snapshot.capturedAtMillis)}"
    }
    private fun refresh(): Boolean? {
        if(table.isEditing && !table.cellEditor.stopCellEditing()) return null
        val updated=refreshComparison(session)
        if(updated==null) {
            statusLabel.text="Refresh failed or canceled. Displayed snapshot is unchanged; export requires a successful check."
            return null
        }
        val (fresh,comparison)=updated
        val changed=!session.snapshot.sameCatalog(fresh.snapshot)
        session=fresh
        currentComparison=comparison
        model.refresh(comparison)
        updateSnapshotLabel()
        statusLabel.text=if(changed) "Catalog changed. Unchanged selections preserved; review new/changed operations."
            else "Catalog checked. No metadata changes detected."
        return changed
    }
    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0,8)).apply {
        border=JBUI.Borders.empty(4)
        preferredSize=Dimension(1000,650)
        add(JPanel(BorderLayout(8,4)).apply {
            add(snapshotLabel,BorderLayout.CENTER)
            add(JButton("Refresh comparison").apply { addActionListener { refresh() } },BorderLayout.EAST)
            add(statusLabel,BorderLayout.SOUTH)
        },BorderLayout.NORTH)
        val split=JSplitPane(JSplitPane.VERTICAL_SPLIT,JScrollPane(table),JScrollPane(sql)).apply { resizeWeight=.55 }
        add(split,BorderLayout.CENTER)
        add(JLabel("Prerequisites are included automatically. Saving rechecks the catalog; review all SQL before applying it."),BorderLayout.SOUTH)
    }
    private fun updateSql() {
        val result=runCatching { model.sql() }
        sql.text=result.getOrElse { it.message ?: "Select changes to generate a migration." }
        sql.caretPosition=0
        isOKActionEnabled=result.isSuccess
    }
    override fun doOKAction() {
        if(table.isEditing && !table.cellEditor.stopCellEditing()) return
        if(FileDocumentManager.getInstance().getDocument(file)?.immutableCharSequence?.toString()!=sourceText) {
            Messages.showErrorDialog(project,"DBML changed. Reopen the differences before exporting.","Refresh comparison");return
        }
        runCatching { model.sql() }.getOrElse { Messages.showErrorDialog(project,it.message.orEmpty(),"Migration selection");return }
        val target=FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor("Save PostgreSQL migration","","sql"),project)
            .save(file.parent,file.nameWithoutExtension+"-migration.sql")?.file?.toPath() ?: return
        if(!target.fileName.toString().endsWith(".sql",true)) { Messages.showErrorDialog(project,"Choose a .sql destination.","Migration export");return }
        val existing=LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)
        val openDocument=existing?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
        if(openDocument!=null && FileDocumentManager.getInstance().isDocumentUnsaved(openDocument)) {
            Messages.showErrorDialog(project,"Destination has unsaved editor changes. Save it first or choose another file.","Migration export");return
        }
        // Re-read after the destination chooser, immediately before saving. On any catalog
        // change, keep the dialog open and require an explicit review/save of the fresh plan.
        val changed=refresh() ?: return
        if(changed) {
            Messages.showWarningDialog(project,"The PostgreSQL catalog changed since the displayed snapshot. The comparison and SQL preview have been refreshed; review them and save again. No file was written.","Review refreshed comparison")
            return
        }
        val generated=runCatching { model.sql() }.getOrElse { Messages.showErrorDialog(project,it.message.orEmpty(),"Migration selection");return }
        try {
            val temporary=Files.createTempFile(target.parent,".dbml-migration-",".sql")
            try { Files.writeString(temporary,generated);Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING) }
            finally { Files.deleteIfExists(temporary) }
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)?.let {
                it.refresh(false,false)
                com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(it,true)
            }
            super.doOKAction()
        } catch(error: Exception) { Messages.showErrorDialog(project,error.message.orEmpty(),"Cannot save migration") }
    }
}
