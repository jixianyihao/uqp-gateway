import org.apache.hadoop.hive.conf.HiveConf;
import org.apache.hadoop.hive.metastore.HiveMetaStore;
import org.apache.hadoop.hive.metastore.txn.TxnDbUtil;
import org.apache.hadoop.hive.shims.ShimLoader;

// Disposable, isolated Hive 2.3.10 Thrift service for the archive acceptance test.
class StartMetaStore {
    public static void main(String[] args) throws Throwable {
        HiveConf conf = new HiveConf();
        conf.set("javax.jdo.option.ConnectionURL", "jdbc:derby:/tmp/archive-derby;create=true");
        conf.set("javax.jdo.option.ConnectionDriverName", "org.apache.derby.jdbc.EmbeddedDriver");
        conf.set("javax.jdo.option.ConnectionUserName", "APP");
        conf.set("javax.jdo.option.ConnectionPassword", "test-only");
        conf.set("hive.metastore.warehouse.dir", "file:///tmp/default-warehouse");
        conf.set("hive.metastore.schema.verification", "false");
        conf.set("datanucleus.schema.autoCreateAll", "true");
        conf.set("fs.s3a.endpoint", args[0]);
        conf.set("fs.s3a.endpoint.region", args[1]);
        conf.set("fs.s3a.connection.ssl.enabled", Boolean.toString(args[0].startsWith("https://")));
        conf.set("fs.s3a.path.style.access", "true");
        conf.set("fs.s3a.aws.credentials.provider", "software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider");
        TxnDbUtil.prepDb(conf);
        HiveMetaStore.startMetaStore(9083, ShimLoader.getHadoopThriftAuthBridge(), conf);
    }
}
