<template>
  <div class="Box" v-loading="pageLoading" element-loading-text="加载链上数据…">
    <el-alert
      v-if="overview && overview.ready === false"
      :title="'区块链未就绪：' + (overview.reason || '请检查配置与节点')"
      type="warning"
      show-icon
      :closable="false"
      class="chain-alert"
    />
    <el-alert
      v-else-if="overview && overview.ready && overview.eventsError"
      type="warning"
      show-icon
      :closable="false"
      class="chain-alert"
    >
      <template slot="title">事件列表暂不可用：{{ overview.eventsError }}</template>
    </el-alert>
    <el-alert
      v-else-if="overview && overview.ready && !overview.eventsError"
      :title="balanceSnapshotLabel"
      type="info"
      show-icon
      :closable="false"
      class="chain-alert"
    />

    <div class="toolbar">
      <el-button type="primary" icon="el-icon-refresh" :loading="pageLoading" @click="loadData">
        刷新数据
      </el-button>
      <el-button v-if="overview && overview.ready" :loading="reconciling" @click="checkBalances">
        核对最新余额
      </el-button>
    </div>

    <SettlementList ref="settlements" admin />
    <GovernancePanel />
    <div class="dashboard">
      <h2>上次核对的用户余额合计: {{ totalCirculatingDisplay }}</h2>
      <div class="summary">
        <p>注册用户数: {{ registeredUsers }}</p>
        <p>持有时间币用户数（余额 &gt; 0）: {{ holdersCount }}</p>
        <p>当前列表 Mint / Transfer 事件数: {{ mintEventCount }} / {{ transferEventCount }}</p>
        <p>{{ recentSummary }}</p>
      </div>
      <div class="charts">
        <div class="pie-chart" ref="pieChart" />
        <div class="bar-chart" ref="barChart" />
      </div>
    </div>

    <el-card class="transaction-history" shadow="hover">
      <div slot="header" class="card-header">
        <span>链上时间币事件（Mint / Transfer）</span>
      </div>
      <el-input v-model="searchQuery" placeholder="搜索类型、金额、双方、Tx" clearable />
      <el-table :data="paginatedTransactions" style="width: 100%; margin-top: 12px">
        <el-table-column prop="time" label="时间" width="170" />
        <el-table-column label="类型" width="120">
          <template slot-scope="scope">
            {{ eventTypeLabel(scope.row.type) }}
          </template>
        </el-table-column>
        <el-table-column prop="amount" label="数量" width="120" />
        <el-table-column prop="parties" label="说明" min-width="220" />
        <el-table-column prop="txHash" label="交易哈希" min-width="200">
          <template slot-scope="scope">
            <span class="mono">{{ shortHash(scope.row.txHash) }}</span>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 12px"
        @size-change="txSizeChange"
        @current-change="txPageChange"
        :current-page="txPage"
        :page-sizes="[5, 10, 20, 50]"
        :page-size="txPageSize"
        layout="total, sizes, prev, pager, next"
        :total="filteredTransactions.length"
      />
    </el-card>

    <el-card class="user-balance-management" shadow="hover">
      <div slot="header" class="card-header">
        <span>用户链上余额</span>
      </div>
      <el-input v-model="userSearchQuery" placeholder="搜索用户名、邮箱、ID" clearable />
      <el-table :data="paginatedUsers" style="width: 100%; margin-top: 12px">
        <el-table-column prop="id" label="用户ID" width="90" />
        <el-table-column prop="username" label="用户名" width="120" />
        <el-table-column prop="email" label="邮箱" min-width="160" />
        <el-table-column label="角色" width="100">
          <template slot-scope="scope">
            {{ roleLabel(scope.row.role) }}
          </template>
        </el-table-column>
        <el-table-column label="链上余额" width="120">
          <template slot-scope="scope">
            <span v-if="scope.row.coinBalance != null">{{ scope.row.coinBalance }}</span>
            <span v-else class="text-muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="220" fixed="right">
          <template slot-scope="scope">
            <el-button type="text" @click="openMintDialog(scope.row)">增发</el-button>
            <el-button type="text" @click="openTransferDialog(scope.row)">作为转出方划转</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 12px"
        @size-change="userSizeChange"
        @current-change="userPageChange"
        :current-page="userPage"
        :page-sizes="[5, 10, 20, 50]"
        :page-size="userPageSize"
        layout="total, sizes, prev, pager, next"
        :total="filteredUsers.length"
      />
    </el-card>

    <el-dialog
      title="链上增发（mint）"
      :visible.sync="mintDialogVisible"
      width="480px"
      append-to-body
    >
      <p v-if="mintTarget" class="dialog-meta">
        用户：{{ mintTarget.username }}（ID {{ mintTarget.id }}，链上 userId = {{ mintTarget.chainUserId }}）
      </p>
      <el-form label-width="100px">
        <el-form-item label="数量">
          <el-input-number v-model="mintAmount" :min="1" :precision="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="mintRemark" type="textarea" :rows="2" placeholder="仅本地说明，不上链" />
        </el-form-item>
        <el-form-item label="累计额度复核">
          <el-checkbox v-model="mintLifetimeReview">申请超累计阈值多签复核</el-checkbox>
          <p>仅在累计额度触发复核时勾选；审批不能豁免总量和每日上限。1币=1分钟。</p>
        </el-form-item>
      </el-form>
      <span slot="footer">
        <el-button @click="mintDialogVisible = false">取 消</el-button>
        <el-button type="primary" :loading="mintSubmitting" @click="submitMint">确认上链</el-button>
      </span>
    </el-dialog>

    <el-dialog
      title="链上划转（transfer）"
      :visible.sync="transferDialogVisible"
      width="480px"
      append-to-body
    >
      <p v-if="transferFromUser" class="dialog-meta">
        转出方：{{ transferFromUser.username }}（链上 userId = {{ transferFromUser.chainUserId }}）
      </p>
      <el-form label-width="100px">
        <el-form-item label="转入方 userId">
          <el-input v-model="transferToUserId" placeholder="对方用户 ID（字符串）" />
        </el-form-item>
        <el-form-item label="数量">
          <el-input-number v-model="transferAmount" :min="1" :precision="0" style="width: 100%" />
        </el-form-item>
      </el-form>
      <span slot="footer">
        <el-button @click="transferDialogVisible = false">取 消</el-button>
        <el-button type="primary" :loading="transferSubmitting" @click="submitTransfer">确认上链</el-button>
      </span>
    </el-dialog>
  </div>
</template>

<script>
import { postSettlement } from '@/utils/settlement';
import SettlementList from '@/components/SettlementList.vue';
import GovernancePanel from '@/components/GovernancePanel.vue';
import * as echarts from 'echarts';
import request from '@/utils/request';

export default {
  components: { SettlementList, GovernancePanel },
  name: 'CoinView',
  data() {
    return {
      pageLoading: false,
      reconciling: false,
      overview: null,
      users: [],
      transactions: [],
      searchQuery: '',
      userSearchQuery: '',
      userPage: 1,
      userPageSize: 10,
      txPage: 1,
      txPageSize: 10,
      mintDialogVisible: false,
      mintTarget: null,
      mintAmount: 1,
      mintLifetimeReview: false,
      mintRemark: '',
      mintSubmitting: false,
      transferDialogVisible: false,
      transferFromUser: null,
      transferToUserId: '',
      transferAmount: 1,
      transferSubmitting: false,
      pieChartInstance: null,
      barChartInstance: null,
    };
  },
  computed: {
    registeredUsers() {
      return (this.overview && this.overview.registeredUsers) || 0;
    },
    holdersCount() {
      return this.overview && this.overview.holdersCount != null ? this.overview.holdersCount : '—';
    },
    mintEventCount() {
      return (this.overview && this.overview.mintEventCount) || 0;
    },
    transferEventCount() {
      return (this.overview && this.overview.transferEventCount) || 0;
    },
    totalCirculatingDisplay() {
      if (!this.overview || this.overview.ready === false) return '—';
      return this.overview.totalCirculating != null ? String(this.overview.totalCirculating) : '—';
    },
    balanceSnapshotLabel() {
      if (!this.overview.balanceScanFinishedAt) return '尚无本合约的余额核对记录。';
      const time = this.overview.balanceScanFinishedAt.replace('T', ' ').slice(0, 19);
      const missing = this.overview.unmeasuredUsers;
      return '最近一轮余额核对完成于' + time + (missing ? '，其中' + missing + '个当前账户尚无读数。' : '。');
    },
    recentSummary() {
      const n = this.transactions.length;
      if (!this.overview || this.overview.ready === false) {
        return '链未连接，无法加载事件。dev 配置请将 blockchain.enabled=true 或使用默认 MySQL profile。';
      }
      if (this.overview.eventsError) {
        return '事件加载异常：' + this.overview.eventsError;
      }
      return `当前展示最近 ${n} 条链上记录。`;
    },
    filteredTransactions() {
      const q = (this.searchQuery || '').trim().toLowerCase();
      if (!q) return this.transactions;
      return this.transactions.filter((row) => {
        const blob = [row.type, row.amount, row.parties, row.txHash, row.time]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        return blob.includes(q);
      });
    },
    filteredUsers() {
      const q = (this.userSearchQuery || '').trim().toLowerCase();
      if (!q) return this.users;
      return this.users.filter((u) => {
        const blob = [u.id, u.username, u.email, u.chainUserId]
          .filter((x) => x != null && x !== '')
          .join(' ')
          .toLowerCase();
        return blob.includes(q);
      });
    },
    paginatedUsers() {
      const start = (this.userPage - 1) * this.userPageSize;
      return this.filteredUsers.slice(start, start + this.userPageSize);
    },
    paginatedTransactions() {
      const start = (this.txPage - 1) * this.txPageSize;
      return this.filteredTransactions.slice(start, start + this.txPageSize);
    },
  },
  watch: {
    userSearchQuery() {
      this.userPage = 1;
    },
    searchQuery() {
      this.txPage = 1;
    },
  },
  mounted() {
    this.loadData();
  },
  beforeDestroy() {
    if (this.pieChartInstance) this.pieChartInstance.dispose();
    if (this.barChartInstance) this.barChartInstance.dispose();
  },
  methods: {
    roleLabel(role) {
      const r = Number(role);
      const m = { 1: '老人', 2: '志愿者', 3: '管理员' };
      return m[r] || '—';
    },
    eventTypeLabel(t) {
      if (t === 'MINT') return '增发(Mint)';
      if (t === 'TRANSFER') return '划转(Transfer)';
      if (t === 'PARSE_ERROR') return '解析失败';
      return t || '—';
    },
    shortHash(h) {
      if (!h || h.length < 14) return h || '—';
      return `${h.slice(0, 10)}…${h.slice(-6)}`;
    },
    userSizeChange(val) {
      this.userPageSize = val;
      this.userPage = 1;
    },
    userPageChange(val) {
      this.userPage = val;
    },
    txSizeChange(val) {
      this.txPageSize = val;
      this.txPage = 1;
    },
    txPageChange(val) {
      this.txPage = val;
    },
    async checkBalances() {
      this.reconciling = true;
      try {
        const res = await request.post('/administrator/chain/reconcile?autoFix=false');
        if (res.code === 1) await this.loadData();
        else this.$message.error(res.msg || '余额核对失败');
      } catch (e) {
        this.$message.error('余额核对未完成');
      } finally {
        this.reconciling = false;
      }
    },
    loadData() {
      this.pageLoading = true;
      return request
        .get('/administrator/chain/overview?eventLimit=100')
        .then((res) => {
          if (res.code !== 1 || !res.data) {
            this.$message.error(res.msg || '加载失败');
            return;
          }
          this.overview = res.data;
          this.users = Array.isArray(res.data.users) ? res.data.users : [];
          this.transactions = Array.isArray(res.data.events) ? res.data.events : [];
          this.$nextTick(() => this.updateCharts());
        })
        .catch((e) => {
          console.error(e);
          this.$message.error('请求失败');
        })
        .finally(() => {
          this.pageLoading = false;
        });
    },
    updateCharts() {
      if (!this.$refs.pieChart || !this.$refs.barChart) return;
      const mint = Number(this.mintEventCount) || 0;
      const tr = Number(this.transferEventCount) || 0;
      if (!this.pieChartInstance) this.pieChartInstance = echarts.init(this.$refs.pieChart);
      this.pieChartInstance.setOption({
        title: { text: '链上事件类型', left: 'center' },
        tooltip: { trigger: 'item' },
        series: [
          {
            name: '事件',
            type: 'pie',
            radius: ['40%', '70%'],
            data: [
              { value: mint, name: 'Mint 增发' },
              { value: tr, name: 'Transfer 划转' },
            ],
          },
        ],
      });

      const top = [...this.users]
        .filter((u) => u.coinBalance != null)
        .sort((a, b) => {
          const na = Number(a.coinBalance);
          const nb = Number(b.coinBalance);
          if (Number.isFinite(na) && Number.isFinite(nb)) {
            return nb - na;
          }
          return String(b.coinBalance).localeCompare(String(a.coinBalance), undefined, { numeric: true });
        })
        .slice(0, 5);

      if (!this.barChartInstance) this.barChartInstance = echarts.init(this.$refs.barChart);
      this.barChartInstance.setOption({
        title: { text: '余额 Top5', left: 'center' },
        tooltip: { trigger: 'axis' },
        xAxis: {
          type: 'category',
          data: top.length ? top.map((u) => u.username || `ID${u.id}`) : ['暂无'],
        },
        yAxis: { type: 'value' },
        series: [
          {
            name: '链上余额',
            type: 'bar',
            data: top.length ? top.map((u) => Number(u.coinBalance)) : [0],
          },
        ],
      });
    },
    openMintDialog(row) {
      if (!this.overview || !this.overview.ready) {
        this.$message.warning('区块链未就绪，无法增发');
        return;
      }
      this.mintTarget = row;
      this.mintAmount = 1;
      this.mintLifetimeReview = false;
      this.mintRemark = '';
      this.mintDialogVisible = true;
    },
    submitMint() {
      if (!this.mintTarget || this.mintSubmitting) return;
      const amt = Number(this.mintAmount);
      if (!amt || amt < 1) {
        this.$message.warning('请输入有效数量');
        return;
      }
      this.mintSubmitting = true;
      postSettlement('/administrator/chain/mint', {
          userId: String(this.mintTarget.chainUserId || this.mintTarget.id),
          amount: String(Math.floor(amt)),
          lifetimeReview: this.mintLifetimeReview,
        })
        .then((res) => {
          if (res.code === 1) {
            this.$message.success('增发请求已受理，请在结算记录查看最终结果');
            this.$refs.settlements.load();
            this.mintDialogVisible = false;
            this.loadData();
          } else {
            this.$message.error(res.msg || '失败');
          }
        })
        .catch((e) => {
          console.error(e);
          this.$message.error(e.message || '请求结果待核对，保持原参数重试将复用原编号');
        })
        .finally(() => {
          this.mintSubmitting = false;
        });
    },
    openTransferDialog(row) {
      if (!this.overview || !this.overview.ready) {
        this.$message.warning('区块链未就绪');
        return;
      }
      this.transferFromUser = row;
      this.transferToUserId = '';
      this.transferAmount = 1;
      this.transferDialogVisible = true;
    },
    submitTransfer() {
      if (!this.transferFromUser || this.transferSubmitting) return;
      const to = (this.transferToUserId || '').trim();
      if (!to) {
        this.$message.warning('请填写转入方 userId');
        return;
      }
      const amt = Number(this.transferAmount);
      if (!amt || amt < 1) {
        this.$message.warning('请输入有效数量');
        return;
      }
      this.transferSubmitting = true;
      postSettlement('/administrator/chain/transfer', {
          fromUserId: String(this.transferFromUser.chainUserId || this.transferFromUser.id),
          toUserId: to,
          amount: String(Math.floor(amt)),
        })
        .then((res) => {
          if (res.code === 1) {
            this.$message.success('划转请求已受理，请在结算记录查看最终结果');
            this.$refs.settlements.load();
            this.transferDialogVisible = false;
            this.loadData();
          } else {
            this.$message.error(res.msg || '失败');
          }
        })
        .catch((e) => {
          console.error(e);
          this.$message.error(e.message || '请求结果待核对，保持原参数重试将复用原编号');
        })
        .finally(() => {
          this.transferSubmitting = false;
        });
    },
  },
};
</script>

<style scoped>
.Box {
  padding: 20px;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  background: #fafafa;
}
.chain-alert {
  margin-bottom: 12px;
}
.alert-detail {
  margin-top: 8px;
  font-size: 13px;
  line-height: 1.6;
  color: #606266;
}
.alert-detail code {
  padding: 0 4px;
  background: #f4f4f5;
  border-radius: 3px;
  font-size: 12px;
}
.toolbar {
  margin-bottom: 12px;
}
.dashboard {
  padding: 20px;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  background: #fff;
  margin-bottom: 20px;
}
.summary p {
  margin: 6px 0;
  color: #606266;
}
.charts {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  margin-top: 20px;
  flex-wrap: wrap;
}
.pie-chart,
.bar-chart {
  flex: 1;
  min-width: 280px;
  height: 300px;
}
.transaction-history,
.user-balance-management {
  margin-bottom: 20px;
}
.card-header {
  font-weight: 600;
}
.dialog-meta {
  color: #606266;
  font-size: 13px;
  margin: 0 0 12px;
}
.mono {
  font-family: Consolas, monospace;
  font-size: 12px;
}
.text-muted {
  color: #909399;
}
</style>
