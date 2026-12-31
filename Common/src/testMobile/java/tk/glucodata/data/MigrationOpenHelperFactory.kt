package tk.glucodata.data

import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/**
 * For `MigrationTestHelper`. Room checks that a database has the requested name by what follows
 * the last '/', which a Windows path does not have. There the helper goes by its full path instead.
 */
internal class MigrationOpenHelperFactory : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        val name = configuration.name
        if (File.separatorChar == '/' || name == null) return helper
        return object : SupportSQLiteOpenHelper by helper {
            override val databaseName: String = configuration.context.getDatabasePath(name).absolutePath
        }
    }
}
