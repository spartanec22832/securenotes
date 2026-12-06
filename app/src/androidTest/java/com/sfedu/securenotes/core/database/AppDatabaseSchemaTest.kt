package com.sfedu.securenotes.core.database

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.data.local.AttachmentEntity
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppDatabaseSchemaTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun exportedSchemaV1IsPackagedAndMatchesVersion1() {
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val schemaJson = testContext.assets
            .open("com.sfedu.securenotes.core.database.AppDatabase/1.json")
            .bufferedReader()
            .use { it.readText() }

        val root = JSONObject(schemaJson)
        val database = root.getJSONObject("database")
        assertEquals(1, database.getInt("version"))

        val entities = database.getJSONArray("entities")
        val tableNames = (0 until entities.length()).map {
            entities.getJSONObject(it).getString("tableName")
        }.toSet()
        assertEquals(setOf("categories", "notes", "attachments"), tableNames)
    }

    @Test
    fun schemaCreatesExpectedTablesColumnsIndicesAndForeignKeys() {
        val sqliteDb = db.openHelper.writableDatabase

        // Foreign keys must be active
        sqliteDb.query("PRAGMA foreign_keys").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }

        // Verify exactly three domain tables exist
        val tables = queryTableNames(sqliteDb)
        assertTrue(tables.containsAll(listOf("categories", "notes", "attachments")))
        assertFalse(tables.any { it.contains("journal", ignoreCase = true) || it.contains("fts", ignoreCase = true) })

        // Verify categories columns
        val categoryColumns = queryColumns(sqliteDb, "categories")
        assertEquals(setOf("id", "name", "createdAt"), categoryColumns.keys)
        assertEquals("TEXT", categoryColumns.getValue("id").type)
        assertTrue(categoryColumns.getValue("id").notNull)
        assertEquals("TEXT", categoryColumns.getValue("name").type)
        assertTrue(categoryColumns.getValue("name").notNull)
        assertEquals("INTEGER", categoryColumns.getValue("createdAt").type)
        assertTrue(categoryColumns.getValue("createdAt").notNull)

        // Verify notes columns and defaults
        val noteColumns = queryColumns(sqliteDb, "notes")
        assertEquals(
            setOf(
                "id", "title", "plainContent", "encryptedContent", "isProtected",
                "categoryId", "isFavorite", "createdAt", "updatedAt", "revision"
            ),
            noteColumns.keys
        )
        assertEquals("TEXT", noteColumns.getValue("id").type)
        assertEquals("BLOB", noteColumns.getValue("encryptedContent").type)
        assertFalse(noteColumns.getValue("plainContent").notNull)
        assertFalse(noteColumns.getValue("encryptedContent").notNull)
        assertEquals("0", noteColumns.getValue("isFavorite").defaultValue)
        assertEquals("0", noteColumns.getValue("revision").defaultValue)

        // Verify notes indices
        val noteIndices = queryIndices(sqliteDb, "notes")
        assertTrue(noteIndices.any { it.columns == listOf("categoryId") && !it.unique })
        assertTrue(noteIndices.any { it.columns == listOf("updatedAt") && !it.unique })
        assertTrue(noteIndices.any { it.columns == listOf("isFavorite", "updatedAt") && !it.unique })

        // Verify notes foreign key -> categories(id) ON DELETE SET NULL
        val noteFks = queryForeignKeys(sqliteDb, "notes")
        assertEquals(1, noteFks.size)
        assertEquals("categories", noteFks[0].table)
        assertEquals("categoryId", noteFks[0].from)
        assertEquals("id", noteFks[0].to)
        assertEquals("SET NULL", noteFks[0].onDelete)

        // Verify attachments columns, indices, and FK
        val attachmentColumns = queryColumns(sqliteDb, "attachments")
        assertEquals(
            setOf(
                "id", "noteId", "displayName", "mimeType",
                "sizeBytes", "storageName", "isEncrypted", "createdAt"
            ),
            attachmentColumns.keys
        )
        assertEquals("TEXT", attachmentColumns.getValue("id").type)
        assertEquals("TEXT", attachmentColumns.getValue("noteId").type)

        val attachmentIndices = queryIndices(sqliteDb, "attachments")
        assertTrue(attachmentIndices.any { it.columns == listOf("noteId") && !it.unique })
        assertTrue(attachmentIndices.any { it.columns == listOf("storageName") && it.unique })

        val attachmentFks = queryForeignKeys(sqliteDb, "attachments")
        assertEquals(1, attachmentFks.size)
        assertEquals("notes", attachmentFks[0].table)
        assertEquals("noteId", attachmentFks[0].from)
        assertEquals("id", attachmentFks[0].to)
        assertEquals("CASCADE", attachmentFks[0].onDelete)
    }

    @Test
    fun uuidsAreStoredAsCanonicalTextNeverBlob() = runBlocking {
        val categoryId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val noteId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        val attachmentId = UUID.fromString("99999999-8888-7777-6666-555555555555")

        db.categoryDao().insert(CategoryEntity(categoryId, "Work", 100L))
        db.noteDao().insert(
            NoteEntity(
                id = noteId,
                title = "Title",
                plainContent = "Body",
                encryptedContent = null,
                isProtected = false,
                categoryId = categoryId,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 100L,
                revision = 0L
            )
        )
        assertTrue(
            db.attachmentDao().insertAttachmentWithNoteRevision(
                attachment = AttachmentEntity(
                    id = attachmentId,
                    noteId = noteId,
                    displayName = "file.txt",
                    mimeType = "text/plain",
                    sizeBytes = 12L,
                    storageName = "att-uuid-1",
                    isEncrypted = false,
                    createdAt = 100L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 200L
            )
        )

        val sqliteDb = db.openHelper.readableDatabase
        sqliteDb.query("SELECT typeof(id), id FROM categories").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("text", c.getString(0))
            assertEquals(categoryId.toString(), c.getString(1))
        }
        sqliteDb.query("SELECT typeof(id), id, typeof(categoryId), categoryId FROM notes").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("text", c.getString(0))
            assertEquals(noteId.toString(), c.getString(1))
            assertEquals("text", c.getString(2))
            assertEquals(categoryId.toString(), c.getString(3))
        }
        sqliteDb.query("SELECT typeof(id), id, typeof(noteId), noteId FROM attachments").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("text", c.getString(0))
            assertEquals(attachmentId.toString(), c.getString(1))
            assertEquals("text", c.getString(2))
            assertEquals(noteId.toString(), c.getString(3))
        }
    }

    @Test
    fun foreignKeysEnforceSetNullAndCascadeAtDatabaseLevel() = runBlocking {
        val categoryId = UUID.randomUUID()
        val noteId = UUID.randomUUID()
        val missingCategoryId = UUID.randomUUID()
        val missingNoteId = UUID.randomUUID()

        // Inserting note with nonexistent categoryId must fail FK
        var categoryFkFailed = false
        try {
            db.noteDao().insert(
                NoteEntity(
                    id = noteId,
                    title = "Orphan",
                    plainContent = "text",
                    encryptedContent = null,
                    isProtected = false,
                    categoryId = missingCategoryId,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
        } catch (_: SQLiteConstraintException) {
            categoryFkFailed = true
        }
        assertTrue("Expected FK constraint failure for missing category", categoryFkFailed)

        // Valid category + note + attachment
        db.categoryDao().insert(CategoryEntity(categoryId, "Personal", 10L))
        db.noteDao().insert(
            NoteEntity(
                id = noteId,
                title = "With category",
                plainContent = "text",
                encryptedContent = null,
                isProtected = false,
                categoryId = categoryId,
                createdAt = 10L,
                updatedAt = 10L
            )
        )
        val attachmentId = UUID.randomUUID()
        assertTrue(
            db.attachmentDao().insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = attachmentId,
                    noteId = noteId,
                    displayName = "doc.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 1024L,
                    storageName = "storage-1",
                    isEncrypted = false,
                    createdAt = 15L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 15L
            )
        )

        // Inserting attachment with nonexistent noteId directly must fail FK
        var attachmentFkFailed = false
        try {
            db.attachmentDao().insertAttachmentRow(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = missingNoteId,
                    displayName = "bad.bin",
                    mimeType = null,
                    sizeBytes = 10L,
                    storageName = "storage-bad",
                    isEncrypted = false,
                    createdAt = 20L
                )
            )
        } catch (_: SQLiteConstraintException) {
            attachmentFkFailed = true
        }
        assertTrue("Expected FK constraint failure for missing note", attachmentFkFailed)

        // Direct SQL delete of category triggers ON DELETE SET NULL
        db.openHelper.writableDatabase.execSQL(
            "DELETE FROM categories WHERE id = ?",
            arrayOf(categoryId.toString())
        )
        val afterCategoryDelete = db.noteDao().getById(noteId)
        assertNotNull(afterCategoryDelete)
        assertNull(afterCategoryDelete!!.categoryId)

        // Deleting note triggers ON DELETE CASCADE on attachments
        assertEquals(1, db.noteDao().deleteById(noteId))
        assertNull(db.attachmentDao().getById(attachmentId))
    }

    @Test
    fun duplicateStorageNameViolatesUniqueIndexAndRollsBackNoteRevision() = runBlocking {
        val noteId = UUID.randomUUID()
        db.noteDao().insert(
            NoteEntity(
                id = noteId,
                title = "Note",
                plainContent = "Body",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                createdAt = 100L,
                updatedAt = 100L,
                revision = 0L
            )
        )

        assertTrue(
            db.attachmentDao().insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = noteId,
                    displayName = "a.txt",
                    mimeType = "text/plain",
                    sizeBytes = 5L,
                    storageName = "same-storage-name",
                    isEncrypted = false,
                    createdAt = 110L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 110L
            )
        )

        var uniqueFailed = false
        try {
            db.attachmentDao().insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = noteId,
                    displayName = "b.txt",
                    mimeType = "text/plain",
                    sizeBytes = 6L,
                    storageName = "same-storage-name",
                    isEncrypted = false,
                    createdAt = 120L
                ),
                expectedNoteRevision = 1L,
                updatedAt = 120L
            )
        } catch (_: SQLiteConstraintException) {
            uniqueFailed = true
        }
        assertTrue(uniqueFailed)

        val noteAfterFailure = db.noteDao().getById(noteId)!!
        assertEquals(1L, noteAfterFailure.revision)
        assertEquals(110L, noteAfterFailure.updatedAt)
        assertEquals(1, db.attachmentDao().getByNoteId(noteId).size)
    }

    private data class ColumnMeta(val type: String, val notNull: Boolean, val defaultValue: String?)
    private data class IndexMeta(val name: String, val unique: Boolean, val columns: List<String>)
    private data class ForeignKeyMeta(val table: String, val from: String, val to: String, val onDelete: String)

    private fun queryTableNames(sqliteDb: SupportSQLiteDatabase): Set<String> {
        val result = mutableSetOf<String>()
        sqliteDb.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { c ->
            while (c.moveToNext()) {
                result += c.getString(0)
            }
        }
        return result
    }

    private fun queryColumns(sqliteDb: SupportSQLiteDatabase, table: String): Map<String, ColumnMeta> {
        val result = mutableMapOf<String, ColumnMeta>()
        sqliteDb.query("PRAGMA table_info(`$table`)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            val typeIdx = c.getColumnIndexOrThrow("type")
            val notNullIdx = c.getColumnIndexOrThrow("notnull")
            val dfltIdx = c.getColumnIndexOrThrow("dflt_value")
            while (c.moveToNext()) {
                result[c.getString(nameIdx)] = ColumnMeta(
                    type = c.getString(typeIdx),
                    notNull = c.getInt(notNullIdx) != 0,
                    defaultValue = if (c.isNull(dfltIdx)) null else c.getString(dfltIdx)
                )
            }
        }
        return result
    }

    private fun queryIndices(sqliteDb: SupportSQLiteDatabase, table: String): List<IndexMeta> {
        val list = mutableListOf<IndexMeta>()
        sqliteDb.query("PRAGMA index_list(`$table`)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            val uniqueIdx = c.getColumnIndexOrThrow("unique")
            while (c.moveToNext()) {
                val indexName = c.getString(nameIdx)
                if (indexName.startsWith("sqlite_autoindex_")) continue
                val unique = c.getInt(uniqueIdx) != 0
                val cols = mutableListOf<String>()
                sqliteDb.query("PRAGMA index_info(`$indexName`)").use { ic ->
                    val colNameIdx = ic.getColumnIndexOrThrow("name")
                    while (ic.moveToNext()) {
                        cols += ic.getString(colNameIdx)
                    }
                }
                list += IndexMeta(indexName, unique, cols)
            }
        }
        return list
    }

    private fun queryForeignKeys(sqliteDb: SupportSQLiteDatabase, table: String): List<ForeignKeyMeta> {
        val list = mutableListOf<ForeignKeyMeta>()
        sqliteDb.query("PRAGMA foreign_key_list(`$table`)").use { c ->
            val tableIdx = c.getColumnIndexOrThrow("table")
            val fromIdx = c.getColumnIndexOrThrow("from")
            val toIdx = c.getColumnIndexOrThrow("to")
            val onDeleteIdx = c.getColumnIndexOrThrow("on_delete")
            while (c.moveToNext()) {
                list += ForeignKeyMeta(
                    table = c.getString(tableIdx),
                    from = c.getString(fromIdx),
                    to = c.getString(toIdx),
                    onDelete = c.getString(onDeleteIdx)
                )
            }
        }
        return list
    }
}
