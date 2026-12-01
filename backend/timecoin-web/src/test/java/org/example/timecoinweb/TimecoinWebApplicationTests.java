package org.example.timecoinweb;

import org.example.timecoinweb.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.example.utils.JwtUtils;
import org.example.pojo.Activity;
import org.example.pojo.VolActivity;
import java.util.Map;
import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.service.TimeCoinChainService;
import org.example.timecoinweb.service.ChainTransactionService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.response.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("dev")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:p0;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "settlement.batch-job-initial-ms=3600000",
        "blockchain.enabled=false", "ai.chat.enabled=false", "app.upload.image-dir=./target/test-images"
        , "security.jwt-secret=test-only-secret-for-p0-regression-32-bytes", "settlement.retry-ms=0", "settlement.mq-enabled=false", "app.redis-enabled=false"
})
class TimecoinWebApplicationTests {
    @Autowired UserService users;
    @Autowired org.example.timecoinweb.mapper.UserMapper userMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired BlockchainProperties blockchain;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean TimeCoinChainService chain;
    @Autowired ChainTransactionService submissions;
    @Autowired org.example.timecoinweb.config.ShardRouting routing;
    @Autowired org.example.timecoinweb.service.SettlementService settlements;
    @Autowired org.example.timecoinweb.agent.PublishAgent publishAgent;
    @Autowired org.example.timecoinweb.agent.PublishConfirmation publishConfirmation;
    @Autowired org.example.timecoinweb.agent.ReviewAgent reviewAgent;
    @Autowired org.example.timecoinweb.agent.AnalyticsAgent analyticsAgent;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean org.example.timecoinweb.service.AiChatService agentModel;
    @MockitoBean(answers = org.mockito.Answers.RETURNS_DEEP_STUBS) Web3j web3j;

    @TestConfiguration
    static class SigningConfig {
        @Bean Credentials testCredentials() { return Credentials.create("1"); }
    }

    @BeforeEach
    void fixtures() {
        jdbc.update("delete from mint_quota_admission");
        jdbc.update("delete from compensation_request");
        jdbc.update("delete from agent_audit");
        jdbc.update("delete from agent_task");
        jdbc.update("delete from agent_review");
        jdbc.update("delete from agent_review_batch");
        blockchain.setEnabled(false);
        jdbc.update("delete from settlement_outbox");
        jdbc.update("delete from settlement_order");
        jdbc.update("delete from chain_submission");
        jdbc.update("delete from chain_tx_log");
        jdbc.update("delete from activity_volunteer");
        jdbc.update("delete from activity");
        jdbc.update("delete from volunteer");
        jdbc.update("delete from old");
        jdbc.update("delete from administrator");
        jdbc.update("delete from `user`");
        jdbc.update("insert into `user` (id,username,password,role) values (1,'admin','test',3),(2,'elder','test',1),(3,'other','test',1)");
        jdbc.update("insert into administrator (id,user_id) values (1,1)");
        jdbc.update("insert into old (id,user_id) values (1,2),(2,3)");
        for (int id = 10; id < 30; id++) {
            jdbc.update("insert into `user` (id,username,password,role) values (?,?,'test',2)", id, "vol" + id);
            jdbc.update("insert into volunteer (id,user_id) values (?,?)", id, id);
        }
        jdbc.update("insert into activity (id,title,quota,remain,deadline,date,`begin`,`end`,address,old_id,administrator_id,status) "
                + "values (1,'test',5,5,DATEADD('DAY',1,CURRENT_TIMESTAMP),DATEADD('DAY',2,CURRENT_DATE),'09:00:00','10:00:00','test',1,1,2)");
    }

    @Test
    void agentConfirmationUsesRealSettlementTransactionAndRejectsOtherOwners() throws Exception {
        var json=new tools.jackson.databind.ObjectMapper();
        var draft=json.readTree("{\"title\":\"购物\",\"description\":\"陪同\",\"quota\":1,\"phone\":\"123\",\"address\":\"一号门\",\"date\":\"2099-11-20\",\"begin\":\"09:00:00\",\"end\":\"10:00:00\",\"deadline\":\"2099-11-19T18:00:00\",\"volunteerReward\":0,\"serviceType\":\"other_service\",\"extraJson\":\"{\\\"customCategory\\\":\\\"购物\\\",\\\"serviceDetails\\\":\\\"陪同\\\"}\"}");
        doAnswer(invocation -> org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(draft)).when(agentModel).reactModel();
        String id=(String)publishAgent.create(2,"agent-integration-001","陪同购物").get("id");
        assertEquals(0,jdbc.queryForObject("select count(*) from settlement_order",Integer.class));
        mvc.perform(get("/users/old/agent/publish/"+id).header("token",token(3,1))).andExpect(status().isNotFound());
        mvc.perform(get("/users/old/agent/publish/"+id).header("token",token(10,2))).andExpect(status().isForbidden());
        assertThrows(Exception.class,()->publishConfirmation.confirm(2,id,0,"0",false));
        publishConfirmation.confirm(2,id,0,"0",true);
        publishConfirmation.confirm(2,id,0,"0",true);
        assertEquals(1,jdbc.queryForObject("select count(*) from settlement_order where owner_id=2",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from activity where title='购物' and old_id=1",Integer.class));
        assertEquals("SUBMITTED",publishAgent.get(2,id).get("state"));
    }

    @Test void explicitPageHelperPluginPaginatesAndClearsItsThreadContext(){
        try(var page=com.github.pagehelper.PageHelper.startPage(2,5)){
            var result=userMapper.selectUsers((short)2,null,null,null,null);
            assertEquals(5,result.size());assertEquals(20,page.getTotal());
        } finally {com.github.pagehelper.PageHelper.clearPage();}
        assertEquals(20,userMapper.selectUsers((short)2,null,null,null,null).size());
    }

    @Test void publishReactHttpUsesJackson3AndNeverPublishesWithoutConfirmation() throws Exception {
        var json=new tools.jackson.databind.ObjectMapper();
        doAnswer(invocation->org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(json.readTree("{\"title\":\"陪同买菜\"}"))).when(agentModel).reactModel();
        var pending=mvc.perform(post("/users/old/agent/publish").header("token",token(2,1)).header("Idempotency-Key","react-http-001")
                .contentType("application/json").content("{\"text\":\"陪同买菜\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        var response=mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("NEEDS_INPUT"))
                .andExpect(jsonPath("$.data.draft.title").value("陪同买菜")).andReturn();
        String id=json.readTree(response.getResponse().getContentAsString()).path("data").path("id").asText();
        mvc.perform(put("/users/old/agent/publish/"+id).header("token",token(2,1)).contentType("application/json")
                .content("{\"revision\":0,\"draft\":{\"title\":\"修订草稿\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(1));
        mvc.perform(post("/users/old/agent/publish/"+id+"/confirm").header("token",token(2,1)).contentType("application/json")
                .content("{\"revision\":1,\"acceptedFee\":\"0\",\"confirmed\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        assertEquals(0,jdbc.queryForObject("select count(*) from settlement_order",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from agent_audit where task_id=? and tool='REACT_COMPLETE'",Integer.class,id));
    }

    @Test void reviewReactChecksAllFiveActivitiesBeforeCompletingWithinBudget() throws Exception {
        var json=new tools.jackson.databind.ObjectMapper();var predictions=json.createArrayNode();
        jdbc.update("update activity set status=1 where id=1");
        for(int id=1;id<=5;id++){
            if(id>1)jdbc.update("insert into activity(id,title,quota,remain,deadline,date,`begin`,`end`,address,old_id,administrator_id,status) "
                    +"select ?,title,quota,remain,deadline,date,`begin`,`end`,address,old_id,administrator_id,1 from activity where id=1",id);
            predictions.addObject().put("activityId",id).put("risk","LOW").put("reason","需要人工核对").putArray("tags");
        }
        var plan=json.createObjectNode().set("reviews",predictions);
        doAnswer(invocation->org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(plan)).when(agentModel).reactModel();
        assertEquals(5,reviewAgent.screen(1,"react-review-five",List.of(1,2,3,4,5)).size());
        assertEquals(5,jdbc.queryForObject("select count(*) from agent_audit where tool='inspect_activity'",Integer.class));
        assertEquals(5,jdbc.queryForObject("select count(*) from agent_review where state='AWAITING_HUMAN' and risk='HIGH'",Integer.class));
        assertEquals(5,jdbc.queryForObject("select count(*) from activity where status=1",Integer.class));
    }

    private void reviewPrediction(int id) throws Exception {
        jdbc.update("update activity set status=1,address='附近',description='请提供验证码' where id=1");
        doAnswer(invocation -> org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(new tools.jackson.databind.ObjectMapper().readTree("{\"reviews\":[{\"activityId\":"+id+",\"risk\":\"LOW\",\"tags\":[],\"reason\":\"模型建议人工核对\"}]}")))
                .when(agentModel).reactModel();
    }
    @Test void reviewRulesCannotBeDowngradedByModelAndHumanDecisionIsAudited() throws Exception {
        reviewPrediction(1);
        var rows=reviewAgent.screen(1,"review-key-001",List.of(1));
        String id=(String)rows.get(0).get("id");
        assertEquals("HIGH",rows.get(0).get("risk"));
        assertEquals(1,jdbc.queryForObject("select status from activity where id=1",Integer.class));
        assertEquals(id,reviewAgent.screen(1,"review-key-001",List.of(1)).get(0).get("id"));
        assertThrows(Exception.class,()->reviewAgent.decide(1,id,"APPROVE","已核实",false));
        reviewAgent.decide(1,id,"REJECT","信息不足，需重新补充",true);
        reviewAgent.decide(1,id,"REJECT","信息不足，需重新补充",true);
        assertEquals(4,jdbc.queryForObject("select status from activity where id=1",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from agent_audit where task_id=? and tool='HUMAN_REVIEW'",Integer.class,id));
        assertThrows(Exception.class,()->reviewAgent.decide(1,id,"APPROVE","改为通过",true));
    }
    @Test void staleReviewAndUnauthorizedAccessAreRejected() throws Exception {
        reviewPrediction(1);String id=(String)reviewAgent.screen(1,"review-key-002",List.of(1)).get(0).get("id");
        jdbc.update("update activity set address='已修改的社区东门' where id=1");
        assertThrows(Exception.class,()->reviewAgent.decide(1,id,"APPROVE","已核实",true));
        assertEquals(1,jdbc.queryForObject("select status from activity where id=1",Integer.class));
        assertThrows(Exception.class,()->reviewAgent.screen(2,"review-key-003",List.of(1)));
        mvc.perform(get("/administrator/agent/reviews").header("token",token(2,1))).andExpect(status().isForbidden());
    }
    @Test void completeReviewedActivityCanBeApprovedWithoutChangingItsForm() throws Exception {
        reviewPrediction(1);
        jdbc.update("update activity set address='社区东区一号门',description='陪同购物',phone='123',extra_json=? where id=1","{\"customCategory\":\"购物\",\"serviceDetails\":\"陪同\"}");
        var rows=reviewAgent.screen(1,"review-approve-001",List.of(1));
        assertEquals("LOW",rows.get(0).get("risk"));
        reviewAgent.decide(1,(String)rows.get(0).get("id"),"APPROVE","已逐项核对资料",true);
        assertEquals(2,jdbc.queryForObject("select status from activity where id=1",Integer.class));
        assertEquals("陪同购物",jdbc.queryForObject("select description from activity where id=1",String.class));
    }
    @Test void revokedRoleDuringModelCallCannotWriteOrReadBusinessData() throws Exception {
        var json=new tools.jackson.databind.ObjectMapper();
        doAnswer(invocation->{jdbc.update("update `user` set role=2 where id=2");return org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(json.readTree("{\"title\":\"买菜\"}"));}).when(agentModel).reactModel();
        assertThrows(Exception.class,()->publishAgent.create(2,"revoked-publish-001","买菜"));
        assertEquals(0,jdbc.queryForObject("select count(*) from agent_task",Integer.class));
        jdbc.update("update activity set status=1 where id=1");
        doAnswer(invocation->{jdbc.update("update `user` set role=2 where id=1");return org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(json.readTree("{\"reviews\":[{\"activityId\":1,\"risk\":\"LOW\",\"tags\":[],\"reason\":\"核对\"}]}"));}).when(agentModel).reactModel();
        assertThrows(Exception.class,()->reviewAgent.screen(1,"revoked-review-001",List.of(1)));
        assertEquals(0,jdbc.queryForObject("select count(*) from agent_review",Integer.class));
        jdbc.update("update `user` set role=3 where id=1");
        doAnswer(invocation->{jdbc.update("update `user` set role=2 where id=1");return org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(json.readTree("{\"tool\":\"coin_daily_flow\",\"start\":\"2026-01-01\",\"end\":\"2026-01-02\"}"));}).when(agentModel).reactModel();
        assertThrows(Exception.class,()->analyticsAgent.answer(1,"时间币趋势"));
        assertEquals(0,jdbc.queryForObject("select count(*) from agent_audit where tool='ANALYTICS_READ'",Integer.class));
    }
    @Test void forgedModelActivityCannotCreateReviewOrModifyAnything() throws Exception {
        reviewPrediction(999);
        assertThrows(Exception.class,()->reviewAgent.screen(1,"review-key-004",List.of(1)));
        assertEquals(0,jdbc.queryForObject("select count(*) from agent_review",Integer.class));
        assertEquals(1,jdbc.queryForObject("select status from activity where id=1",Integer.class));
    }

    private void analyticsPlan(String tool,java.time.LocalDate start,java.time.LocalDate end) throws Exception {
        doAnswer(invocation -> org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(new tools.jackson.databind.ObjectMapper().readTree("{\"tool\":\""+tool+"\",\"start\":\""+start+"\",\"end\":\""+end+"\"}")))
                .when(agentModel).reactModel();
    }
    @Test void analyticsWhitelistAndDateBoundsRejectUnsafeQueries() throws Exception {
        var end=java.time.LocalDate.now();var start=end.minusDays(7);
        analyticsPlan("select * from user",start,end);
        assertThrows(Exception.class,()->analyticsAgent.answer(1,"查询账号"));
        analyticsPlan("coin_daily_flow",start.minusDays(32),end);
        assertThrows(Exception.class,()->analyticsAgent.answer(1,"查流量"));
        analyticsPlan("coin_daily_flow",start,end);
        assertThrows(Exception.class,()->analyticsAgent.answer(2,"查流量"));
        doAnswer(invocation -> org.example.timecoinweb.agent.ScriptedAgentModel.forPlan(new tools.jackson.databind.ObjectMapper().readTree("{\"tool\":\"coin_daily_flow\",\"start\":\""+start+"\",\"end\":\""+end+"\",\"sql\":\"delete from user\"}")))
                .when(agentModel).reactModel();
        assertThrows(Exception.class,()->analyticsAgent.answer(1,"查流量"));
        assertEquals(0,jdbc.queryForObject("select count(*) from agent_audit where tool='ANALYTICS_READ'",Integer.class));
        mvc.perform(post("/administrator/agent/analytics").header("token",token(2,1)).contentType("application/json").content("{\"question\":\"查流量\"}")).andExpect(status().isForbidden());
    }
    @Test void analyticsCountsOnlyInRangeRetainedRegistrations() throws Exception {
        var end=java.time.LocalDate.now();var start=end.minusDays(7);
        jdbc.update("insert into activity_volunteer(activity_id,volunteer_id,create_time) values(1,10,?),(1,11,?),(1,12,?)",start.atStartOfDay(),start.plusDays(1).atStartOfDay(),end.atStartOfDay());
        analyticsPlan("activity_registration_top",start,end);
        var result=analyticsAgent.answer(1,"上周哪个活动报名最多");
        var rows=(List<Map<String,Object>>)result.get("rows");
        assertEquals(1,rows.size());assertEquals("2",rows.get(0).get("value"));
        assertEquals(3,jdbc.queryForObject("select count(*) from activity_volunteer",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from agent_audit where tool='ANALYTICS_READ'",Integer.class));
    }
    @Test void analyticsFlowExcludesMintAndEndBoundaryAndFillsMissingDays() throws Exception {
        var end=java.time.LocalDate.now();var start=end.minusDays(2);
        jdbc.update("insert into chain_tx_log(tx_type,to_account,amount,create_time) values('TRANSFER','1',7,?),('TRANSFER','1',8,?),('MINT','1',100,?),('TRANSFER','1',99,?)",start.atStartOfDay(),start.atTime(12,0),start.atTime(13,0),end.atStartOfDay());
        analyticsPlan("coin_daily_flow",start,end);
        var result=analyticsAgent.answer(1,"时间币流转趋势");
        var rows=(List<Map<String,Object>>)result.get("rows");
        assertEquals(2,rows.size());assertEquals("15",rows.get(0).get("value"));assertEquals("0",rows.get(1).get("value"));
        assertTrue(result.get("answer").toString().contains("15时间币"));
        assertEquals(4,jdbc.queryForObject("select count(*) from chain_tx_log",Integer.class));
    }

    @Test
    void knowledgeManagementRequiresAdminAndChatUsesAsyncDispatch() throws Exception {
        String elder=JwtUtils.generateJwt(Map.of("id",2,"role",1));
        mvc.perform(get("/administrator/knowledge").header("token",elder)).andExpect(status().isForbidden());
        org.springframework.test.web.servlet.MvcResult result=mvc.perform(post("/users/old/ai/chat").header("token",elder)
                .contentType("application/json").content("{\"message\":\"客服电话\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("GUARDRAIL"));
    }

    @Test
    void repeatedCancellationReturnsOnlyOneSlot() {
        assertEquals("1", users.volAcceptActivity(1, 10));
        users.volCancel(10, 1);
        users.volCancel(10, 1);
        assertInventory(5, 0);
    }

    @Test
    void cancellingWithoutRegistrationDoesNotCreateSlots() {
        users.volCancel(10, 1);
        assertInventory(5, 0);
    }

    @Test
    void registrationAndCancellationRejectExpiredDeadline() {
        users.volAcceptActivity(1, 10);
        jdbc.update("update activity set deadline=DATEADD('DAY',-1,CURRENT_TIMESTAMP)");
        assertThrows(IllegalStateException.class, () -> users.volAcceptActivity(1, 11));
        assertThrows(IllegalStateException.class, () -> users.volCancel(10, 1));
        assertInventory(4, 1);
    }

    @Test
    void unapprovedAndFinishedActivitiesRejectRegistration() {
        for (int status : new int[]{1, 4, 5}) {
            jdbc.update("update activity set status=?", status);
            assertThrows(IllegalStateException.class, () -> users.volAcceptActivity(1, 10));
        }
        assertInventory(5, 0);
    }

    @Test
    void competingRegistrationsCannotOversell() throws Exception {
        concurrently(i -> users.volAcceptActivity(1, 10 + i));
        assertInventory(0, 5);
    }

    @Test
    void concurrentDuplicateRegistrationConsumesOnlyOneSlot() throws Exception {
        concurrently(i -> users.volAcceptActivity(1, 10));
        assertInventory(4, 1);
    }

    @Test
    void concurrentCancellationReturnsOnlyOneSlot() throws Exception {
        users.volAcceptActivity(1, 10);
        concurrently(i -> users.volCancel(10, 1));
        assertInventory(5, 0);
    }

    @Test
    void inconsistentInventoryRollsBackCancellation() {
        users.volAcceptActivity(1, 10);
        jdbc.update("update activity set remain=quota");
        assertThrows(IllegalStateException.class, () -> users.volCancel(10, 1));
        assertInventory(5, 1);
    }

    private void assertInventory(int remaining, int registrations) {
        assertEquals(remaining, jdbc.queryForObject("select remain from activity where id=1", Integer.class));
        assertEquals(registrations, jdbc.queryForObject("select count(*) from activity_volunteer", Integer.class));
    }

    @Test
    void statsRequireAdminButNoticesRemainPublic() throws Exception {
        mvc.perform(get("/dashboard/stats")).andExpect(status().isUnauthorized());
        mvc.perform(get("/dashboard/stats").header("token", token(2, 1))).andExpect(status().isForbidden());
        mvc.perform(get("/dashboard/stats").header("token", token(1, 3))).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(1));
        mvc.perform(get("/dashboard/notices")).andExpect(status().isOk());
        mvc.perform(get("/administrator/notices/cache-metrics")).andExpect(status().isUnauthorized());
        mvc.perform(get("/administrator/notices/cache-metrics").header("token", token(2, 1))).andExpect(status().isForbidden());
        mvc.perform(get("/administrator/notices/cache-metrics").header("token", token(1, 3)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.requests").isNumber());
    }

    @Test
    void publicRegistrationCannotCreateAdminOrUnknownRole() throws Exception {
        for (int role : new int[]{0, 3, 4}) {
            mvc.perform(post("/register").contentType("application/json")
                    .content("{\"username\":\"intruder\",\"password\":\"test\",\"role\":" + role + "}"))
                    .andExpect(jsonPath("$.code").value(0));
        }
        assertEquals(0, jdbc.queryForObject("select count(*) from `user` where username='intruder'", Integer.class));
    }

    @Test
    void authenticatedAdminCanCreateAnotherAdmin() throws Exception {
        mvc.perform(post("/administrator/users").header("token", token(1, 3)).contentType("application/json")
                .content("{\"username\":\"newadmin\",\"password\":\"test-password-123\",\"role\":3}"))
                .andExpect(jsonPath("$.code").value(1));
        assertEquals(1, jdbc.queryForObject("select count(*) from administrator a join `user` u on a.user_id=u.id where u.username='newadmin'", Integer.class));
    }

    @Test
    void invalidOrStaleIdentityIsRejected() throws Exception {
        mvc.perform(get("/info").header("token", token(2, 3))).andExpect(status().isUnauthorized());
        mvc.perform(get("/info").header("token", token(9999, 1))).andExpect(status().isUnauthorized());
        mvc.perform(get("/info").header("token", "invalid")).andExpect(status().isUnauthorized());
        mvc.perform(get("/administrator/users").header("token", token(10, 2))).andExpect(status().isForbidden());
    }

    @Test
    void profileNeverSerializesPassword() throws Exception {
        mvc.perform(get("/info").header("token", token(2, 1)))
                .andExpect(jsonPath("$.data.password").doesNotExist());
    }

    @Test
    void otherElderCannotReadEditDeleteOrCompleteActivity() throws Exception {
        String other = token(3, 1);
        mvc.perform(get("/users/old/status").param("id", "1").header("token", other))
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(put("/users/old").header("token", other).contentType("application/json").content("{\"id\":1,\"title\":\"stolen\"}"))
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(delete("/users/old/1").header("token", other)).andExpect(jsonPath("$.code").value(0));
        mvc.perform(put("/users/old/status").header("token", other).contentType("application/json")
                .content("{\"activityId\":1,\"userId\":10,\"status\":1}"))
                .andExpect(jsonPath("$.code").value(0));
        assertEquals("test", jdbc.queryForObject("select title from activity where id=1", String.class));
    }

    @Test
    void editingCannotChangeOwnerApprovalOrRemainingSlots() {
        jdbc.update("update activity set status=1");
        Activity change = new Activity();
        change.setId(1);
        change.setTitle("updated");
        change.setOldId(2);
        change.setAdministratorId(999);
        change.setStatus((short) 2);
        change.setRemain((short) 99);
        users.update(change, 2);
        assertEquals(1, jdbc.queryForObject("select old_id from activity", Integer.class));
        assertEquals(1, jdbc.queryForObject("select status from activity", Integer.class));
        assertInventory(5, 0);
    }

    @Test
    void registeredActivityCannotBeEditedOrDeleted() {
        users.volAcceptActivity(1, 10);
        Activity change = new Activity();
        change.setId(1);
        assertThrows(IllegalStateException.class, () -> users.update(change, 2));
        assertThrows(IllegalStateException.class, () -> users.oldDeleteActivity(List.of(1), 2));
        assertInventory(4, 1);
    }

    @Test
    void completionBeforeActivityEndIsRejected() {
        users.volAcceptActivity(1, 10);
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        assertThrows(IllegalStateException.class, () -> users.updateVolActivity(change, 2));
    }

    @Test
    void signOnlyUpdateDoesNotResetPaymentAndPaidCompletionCannotBeRevoked() {
        users.volAcceptActivity(1, 10);
        jdbc.update("update activity_volunteer set status=1,reward_paid=1");
        VolActivity change = volunteerChange();
        change.setSign((short) 1);
        change.setRewardPaid((short) 0);
        users.updateVolActivity(change, 2);
        assertEquals(1, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
        change.setStatus((short) 0);
        assertThrows(IllegalStateException.class, () -> users.updateVolActivity(change, 2));
    }

    @Test
    void clientCannotForgePaymentFlag() {
        users.volAcceptActivity(1, 10);
        VolActivity change = volunteerChange();
        change.setSign((short) 1);
        change.setRewardPaid((short) 1);
        users.updateVolActivity(change, 2);
        assertEquals(0, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
    }

    private VolActivity volunteerChange() {
        VolActivity value = new VolActivity();
        value.setActivityId(1);
        value.setUserId(10);
        return value;
    }

    private String token(int id, int role) {
        return JwtUtils.generateJwt(Map.of("id", id, "role", role));
    }

    @Test
    void confirmedReceiptUpdatesLedgerOnlyOnce() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        jdbc.update("update `user` set coin_balance=20 where id=2");
        String hash = chain.transfer("2", "10", BigInteger.TEN, "VOLUNTEER_REWARD", "activity:1,vol:10");
        assertEquals(hash, chain.transfer("2", "10", BigInteger.TEN, "VOLUNTEER_REWARD", "activity:1,vol:10"));
        assertEquals(10L, balance(2));
        assertEquals(10L, balance(10));
        assertEquals(1, jdbc.queryForObject("select count(*) from chain_tx_log", Integer.class));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
    }

    @Test
    void revertedReceiptDoesNotPayOrCompleteService() throws Exception {
        mockChain(new AtomicBoolean(true), true);
        prepareReward();
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        assertEquals("RETRY", completeAndProcess(change));
        assertEquals(20L, balance(2));
        assertEquals(0L, balance(10));
        assertEquals(0, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
        assertEquals("FAILED", jdbc.queryForObject("select state from chain_submission", String.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from chain_tx_log", Integer.class));
    }

    @Test
    void timedOutRewardResumesOriginalTransactionAfterServiceRecreation() throws Exception {
        AtomicBoolean mined = new AtomicBoolean(false);
        mockChain(mined, false);
        prepareReward();
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        assertEquals("RETRY", completeAndProcess(change));
        String hash = jdbc.queryForObject("select tx_hash from chain_submission", String.class);
        assertEquals(20L, balance(2));
        assertEquals(0, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
        mined.set(true);
        ChainTransactionService restarted = new ChainTransactionService(jdbc,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()),
                blockchain, provider(web3j), provider(Credentials.create("1")), routing);
        assertEquals(hash, restarted.resume(hash));
        assertEquals("SUCCEEDED", completeAndProcess(change));
        assertEquals(10L, balance(2));
        assertEquals(10L, balance(10));
        assertEquals(1, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
    }

    @Test
    void ledgerFailureRollsBackAndCanResumeWithoutSecondPayment() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        prepareReward();
        jdbc.update("update `user` set coin_balance=0 where id=2");
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        assertEquals("RETRY", completeAndProcess(change));
        assertEquals("CONFIRMED", jdbc.queryForObject("select state from chain_submission", String.class));
        assertEquals(0, jdbc.queryForObject("select ledger_applied from chain_submission", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from chain_tx_log", Integer.class));
        jdbc.update("update `user` set coin_balance=20 where id=2");
        assertEquals("SUCCEEDED", completeAndProcess(change));
        assertEquals(10L, balance(2));
        assertEquals(10L, balance(10));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
    }

    @Test
    void sameBusinessCannotChangeAmountAndOverflowIsRejected() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        jdbc.update("update `user` set coin_balance=20 where id=2");
        chain.transfer("2", "10", BigInteger.TEN, "VOLUNTEER_REWARD", "activity:1,vol:10");
        assertThrows(IllegalStateException.class, () -> chain.transfer("2", "10", BigInteger.ONE, "VOLUNTEER_REWARD", "activity:1,vol:10"));
        assertThrows(IllegalArgumentException.class, () -> chain.mint("2", BigInteger.ONE.shiftLeft(63)));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void broadcastTransportFailurePreservesCredentialAndReportsHash() throws Exception {
        mockChain(new AtomicBoolean(false), false);
        when(web3j.ethSendRawTransaction(anyString())).thenAnswer(call -> {
            Request request = mock(Request.class);
            when(request.send()).thenThrow(new java.io.IOException("connection lost"));
            return request;
        });
        jdbc.update("update `user` set coin_balance=20 where id=2");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> chain.transfer("2", "10", BigInteger.TEN, "VOLUNTEER_REWARD", "activity:1,vol:10"));
        String hash = jdbc.queryForObject("select tx_hash from chain_submission", String.class);
        assertTrue(failure.getMessage().contains(hash));
        assertEquals("PREPARED", jdbc.queryForObject("select state from chain_submission", String.class));
        assertEquals(20L, balance(2));
        assertEquals(0L, balance(10));
    }

    @Test
    void separateTransactionsReserveDifferentNonces() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        chain.mint("2", BigInteger.TEN);
        chain.mint("2", BigInteger.ONE);
        assertEquals(11L, balance(2));
        assertEquals(2, jdbc.queryForObject("select count(distinct nonce_value) from chain_submission", Integer.class));
        verify(web3j, times(2)).ethSendRawTransaction(anyString());
    }

    @Test
    void administratorRecoveryDoesNotExposeRawSignedTransactions() throws Exception {
        mockChain(new AtomicBoolean(false), false);
        assertThrows(IllegalStateException.class, () -> chain.mint("2", BigInteger.ONE));
        mvc.perform(get("/administrator/chain/transactions").header("token", token(1, 3)))
                .andExpect(jsonPath("$.data[0].state").value("SUBMITTED"))
                .andExpect(jsonPath("$.data[0].raw_tx").doesNotExist());
        mvc.perform(post("/administrator/chain/transactions/anything/resume").header("token", token(2, 1)))
                .andExpect(status().isForbidden());
    }

    @Test
    void whitelistMatchesPathsRatherThanKeywords() throws Exception {
        org.example.timecoinweb.interceptor.LoginCheckInterceptor interceptor =
                new org.example.timecoinweb.interceptor.LoginCheckInterceptor(mock(org.example.timecoinweb.mapper.UserMapper.class), new org.example.timecoinweb.service.UserAuthCache(0));
        for (String path : List.of("/administrator/login", "/administrator/register", "/administrator/image", "/users/old/info")) {
            org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest("GET", path);
            org.springframework.mock.web.MockHttpServletResponse response = new org.springframework.mock.web.MockHttpServletResponse();
            assertFalse(interceptor.preHandle(request, response, new Object()));
            assertEquals(401, response.getStatus());
        }
    }

    @Test
    void weakJwtSecretIsRejectedAndTamperedTokenIsRejected() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> JwtUtils.configureSecret("short"));
        String original = token(2, 1);
        String tampered = original.substring(0, original.lastIndexOf('.') + 1) + "invalid-signature";
        mvc.perform(get("/info").header("token", tampered)).andExpect(status().isUnauthorized());
    }

    @Test
    void concurrentCompletionDoesNotExhaustPoolOrPayTwice() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        prepareReward();
        concurrently(i -> {
            VolActivity change = volunteerChange();
            change.setStatus((short) 1);
            users.updateVolActivity(change, 2);
        });
        String order = jdbc.queryForObject("select id from settlement_order", String.class);
        concurrently(i -> settlements.process(order));
        assertEquals(10L, balance(2));
        assertEquals(10L, balance(10));
        assertEquals(1, jdbc.queryForObject("select count(*) from chain_tx_log", Integer.class));
        assertEquals(1, jdbc.queryForObject("select reward_paid from activity_volunteer", Integer.class));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
    }

    @Test
    void failedCompletionWriteRollsBackLedgerButRetainsConfirmedTransaction() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        prepareReward();
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        jdbc.execute("alter table activity_volunteer add constraint p0_reject_completed check (status is null or status <> 1)");
        try {
            assertEquals("RETRY", completeAndProcess(change));
            assertEquals(20L, balance(2));
            assertEquals(0L, balance(10));
            assertEquals(0, jdbc.queryForObject("select count(*) from chain_tx_log", Integer.class));
            assertEquals(0, jdbc.queryForObject("select ledger_applied from chain_submission", Integer.class));
            assertEquals("CONFIRMED", jdbc.queryForObject("select state from chain_submission", String.class));
        } finally {
            jdbc.execute("alter table activity_volunteer drop constraint p0_reject_completed");
        }
        assertEquals("SUCCEEDED", completeAndProcess(change));
        assertEquals(10L, balance(2));
        assertEquals(10L, balance(10));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
    }

    @Test
    void endedActivityIsRejectedEvenBeforeScheduledStatusRefresh() {
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE)");
        assertThrows(IllegalStateException.class, () -> users.volAcceptActivity(1, 10));
        assertInventory(5, 0);
    }

    private long balance(int userId) {
        return jdbc.queryForObject("select coin_balance from `user` where id=?", Long.class, userId);
    }

    private String completeAndProcess(VolActivity change) {
        Map<String, Object> accepted = users.updateVolActivity(change, 2);
        String id = (String) accepted.get("settlementId");
        if (id == null) return (String) accepted.get("state");
        settlements.process(id);
        return (String) settlements.get(id, 2, false).get("state");
    }

    @Test
    void overviewReadsCompletedSnapshotWithoutAccountRpcs() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        doReturn(BigInteger.ZERO).when(chain).balanceOf(anyString());
        doReturn(BigInteger.valueOf(91)).when(chain).balanceOf("1");
        ledgerService.reconcileAll(false);
        clearInvocations(chain);
        mvc.perform(get("/administrator/chain/overview").header("token", token(1,3)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalCirculating").value("91"))
                .andExpect(jsonPath("$.data.holdersCount").value(1))
                .andExpect(jsonPath("$.data.users[0].balanceDiff").value("91"))
                .andExpect(jsonPath("$.data.balanceScanFinishedAt").isString());
        blockchain.setContractAddress("0x0000000000000000000000000000000000000002");
        mvc.perform(get("/administrator/chain/overview").header("token", token(1,3)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.balanceScanFinishedAt").isEmpty())
                .andExpect(jsonPath("$.data.totalCirculating").isEmpty());
        verify(chain, never()).balanceOf(anyString());
    }

    @Test
    void adminDashboardReadsSupplyWithoutScanningAccounts() throws Exception {
        doReturn(true).when(chain).isChainReady();
        doReturn(new BigInteger("9007199254740993")).when(chain).totalSupply();
        mvc.perform(get("/administrator/chain/supply").header("token", token(1,3)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalSupply").value("9007199254740993"));
        verify(chain).totalSupply();
        verify(chain, never()).balanceOf(anyString());
    }

    @Test
    void competingDispatcherSkipsReservedDeliveryUntilRecovery() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        var accepted = settlements.submitTransfer(2, "outbox-reserve-1", "USER_TRANSFER", "2", "10", BigInteger.ONE);
        String id = (String) accepted.get("settlementId");
        assertEquals(List.of(accepted), settlements.list(2, false));
        assertTrue(settlements.list(3, false).isEmpty());
        var dispatcher = spy(new org.example.timecoinweb.service.SettlementDispatcher(jdbc, null, settlements, routing));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatcher, "batchSize", 10);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("publisher timed out");
            throw new java.io.IOException("broker confirm unavailable");
        }).doNothing().when(dispatcher).publish(id);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var first = pool.submit(dispatcher::dispatch);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                dispatcher.dispatch();
                verify(dispatcher).publish(id);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertEquals(0, jdbc.queryForObject("select send_count from settlement_outbox", Integer.class));
        jdbc.update("update settlement_outbox set next_send=CURRENT_TIMESTAMP");
        dispatcher.dispatch();
        dispatcher.dispatch();
        verify(dispatcher, times(2)).publish(id);
        assertEquals(1, jdbc.queryForObject("select send_count from settlement_outbox", Integer.class));
    }

    @Test
    void transferRequestsAreIdempotentAndPayloadIsImmutable() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        jdbc.update("update `user` set coin_balance=20 where id=2");
        Map<String, Object> first = settlements.submitTransfer(2, "transfer-123", "USER_TRANSFER", "2", "10", BigInteger.TEN);
        concurrently(i -> settlements.submitTransfer(2, "transfer-123", "USER_TRANSFER", "2", "10", BigInteger.TEN));
        assertEquals(1, jdbc.queryForObject("select count(*) from settlement_order", Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from settlement_outbox", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> settlements.submitTransfer(2, "transfer-123", "USER_TRANSFER", "2", "10", BigInteger.ONE));
        String id = (String) first.get("settlementId");
        settlements.process(id); settlements.process(id);
        assertEquals("SUCCEEDED", settlements.get(id, 2, false).get("state"));
        assertEquals(10L, balance(2));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
        assertThrows(IllegalStateException.class, () -> settlements.get(id, 3, false));
    }

    @Test
    void publishFeeAndActivityAreRecoverableWithOneRequestId() throws Exception {
        AtomicBoolean mined = new AtomicBoolean(false);
        mockChain(mined, false);
        jdbc.update("update `user` set coin_balance=20 where id=2");
        Activity activity = new Activity();
        activity.setTitle("publish"); activity.setQuota((short) 2);
        activity.setDeadline(java.time.LocalDateTime.now().plusDays(1));
        activity.setDate(java.time.LocalDate.now().plusDays(2));
        activity.setBegin(java.time.LocalTime.of(9, 0)); activity.setEnd(java.time.LocalTime.of(10, 0));
        activity.setAddress("test");
        activity.setServiceType("other_service"); activity.setExtraJson("{\"customCategory\":\"陪伴\",\"serviceDetails\":\"散步\"}");
        Map<String, Object> accepted = users.oldAddActivity(activity, 2, "publish-123");
        String id = (String) accepted.get("settlementId");
        assertEquals(0, jdbc.queryForObject("select status from activity where id=?", Integer.class, accepted.get("activityId")));
        settlements.process(id);
        assertEquals("RETRY", settlements.get(id, 2, false).get("state"));
        assertEquals(id, users.oldAddActivity(activity, 2, "publish-123").get("settlementId"));
        mined.set(true);
        settlements.process(id);
        assertEquals("SUCCEEDED", settlements.get(id, 2, false).get("state"));
        assertEquals(1, jdbc.queryForObject("select status from activity where id=?", Integer.class, accepted.get("activityId")));
        assertEquals(16L, balance(2));
        assertEquals(2, jdbc.queryForObject("select count(*) from activity", Integer.class));
        verify(web3j, times(1)).ethSendRawTransaction(anyString());
        // 发布结算完成后仍保留P0允许删除待审核活动的行为；结算审计记录不删除。
        users.oldDeleteActivity(List.of((Integer) accepted.get("activityId")), 2);
        assertEquals(1, jdbc.queryForObject("select count(*) from activity", Integer.class));
        assertEquals("SUCCEEDED", settlements.get(id, 2, false).get("state"));
    }

    @Test
    void expiredConsumerLeaseIsRecoveredAndRetriesAreBounded() throws Exception {
        mockChain(new AtomicBoolean(false), false);
        String id = (String) settlements.submitTransfer(1, "mint-test-123", "ADMIN_MINT", null, "10", BigInteger.ONE).get("settlementId");
        jdbc.update("update settlement_order set state='PROCESSING',lease_token='dead-process',lease_until=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) where id=?", id);
        for (int i = 0; i < 8; i++) settlements.process(id);
        assertEquals("REVIEW", settlements.get(id, 1, false).get("state"));
        assertEquals(1, jdbc.queryForObject("select count(*) from chain_submission", Integer.class));
        assertEquals("RETRY", settlements.retry(id).get("state"));
    }

    @Test
    void outboxFailureRollsBackAcceptedOrder() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        jdbc.execute("alter table settlement_outbox add constraint reject_outbox check (send_count<0)");
        try {
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> settlements.submitTransfer(2, "rollback-request", "USER_TRANSFER", "2", "10", BigInteger.ONE));
            assertEquals(0, jdbc.queryForObject("select count(*) from settlement_order", Integer.class));
            assertEquals(0, jdbc.queryForObject("select count(*) from chain_submission", Integer.class));
        } finally { jdbc.execute("alter table settlement_outbox drop constraint reject_outbox"); }
    }

    @Test
    void activeRewardCannotBeChangedDeletedOrRevoked() throws Exception {
        mockChain(new AtomicBoolean(false), false); prepareReward();
        VolActivity change = volunteerChange(); change.setStatus((short) 1);
        users.updateVolActivity(change, 2);
        Activity edited = new Activity(); edited.setId(1); edited.setVolunteerReward(1);
        org.example.timecoinweb.service.ActivityService admin = context.getBean(org.example.timecoinweb.service.ActivityService.class);
        assertThrows(IllegalStateException.class, () -> admin.update(edited, 1));
        assertThrows(IllegalStateException.class, () -> admin.deleteById(List.of(1)));
        assertThrows(IllegalStateException.class, () -> users.volCancel(10, 1));
        change.setStatus((short) 0);
        assertThrows(IllegalStateException.class, () -> users.updateVolActivity(change, 2));
    }

    @Test
    void independentSignerServicesReserveUniqueNonces() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        ChainTransactionService second = new ChainTransactionService(jdbc,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()),
                blockchain, provider(web3j), provider(Credentials.create("1")), routing);
        concurrently(i -> {
            try { (i % 2 == 0 ? submissions : second).send("0x", "multi-instance:" + i); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        assertEquals(20, jdbc.queryForObject("select count(distinct nonce_value) from chain_submission", Integer.class));
    }

    @Test
    void acceptedApiDoesNotWaitForRpcAndSettlementAccessIsScoped() throws Exception {
        mockChain(new AtomicBoolean(false), false);
        String body = "{\"userId\":\"10\",\"amount\":\"1\"}";
        mvc.perform(post("/administrator/chain/mint").header("token", token(1, 3)).contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/administrator/chain/mint").header("token", token(1, 3)).header("Idempotency-Key", "api-request-123")
                .contentType("application/json").content(body)).andExpect(jsonPath("$.data.state").value("PENDING"));
        verify(web3j, never()).ethSendRawTransaction(anyString());
        String id = jdbc.queryForObject("select id from settlement_order", String.class);
        mvc.perform(get("/info/settlements/" + id).header("token", token(2, 1))).andExpect(jsonPath("$.code").value(0));
        mvc.perform(post("/administrator/chain/settlements/" + id + "/retry").header("token", token(2, 1))).andExpect(status().isForbidden());
        assertThrows(IllegalArgumentException.class, () -> settlements.submitTransfer(2, "bad-account-123", "USER_TRANSFER", "2", "010", BigInteger.ONE));
    }

    @Autowired org.springframework.context.ApplicationContext context;

    private void prepareReward() {
        users.volAcceptActivity(1, 10);
        // J2：答谢前置签到，现有结算测试须先签到才能进入答谢
        jdbc.update("update activity_volunteer set sign=1 where activity_id=1 and volunteer_id=10");
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE),volunteer_reward=10");
        jdbc.update("update `user` set coin_balance=20 where id=2");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void mockChain(AtomicBoolean mined, boolean reverted) throws Exception {
        IssuanceTestSupport.configure(blockchain);
        doAnswer(call->IssuanceTestSupport.view(call.getArgument(0),blockchain)).when(chain).callView(any());
        blockchain.setEnabled(true);
        blockchain.setContractAddress("0x0000000000000000000000000000000000000001");
        blockchain.setReceiptAttempts(2);
        blockchain.setReceiptPollIntervalMs(0);
        EthChainId chainId = new EthChainId();
        chainId.setResult("0x7a69");
        when(web3j.ethChainId().send()).thenReturn(chainId);
        EthGetTransactionCount nonce = new EthGetTransactionCount();
        nonce.setResult("0x0");
        when(web3j.ethGetTransactionCount(anyString(), eq(DefaultBlockParameterName.PENDING)).send()).thenReturn(nonce);
        java.util.Set<String> broadcastHashes = ConcurrentHashMap.newKeySet();
        when(web3j.ethSendRawTransaction(anyString())).thenAnswer(call -> {
            Request request = mock(Request.class);
            EthSendTransaction sent = new EthSendTransaction();
            sent.setResult(Hash.sha3((String) call.getArgument(0)));
            when(request.send()).thenAnswer(x -> { broadcastHashes.add(sent.getTransactionHash()); return sent; });
            return request;
        });
        when(web3j.ethGetTransactionReceipt(anyString())).thenAnswer(call -> {
            Request request = mock(Request.class);
            EthGetTransactionReceipt response = new EthGetTransactionReceipt();
            if (broadcastHashes.contains((String) call.getArgument(0)) && mined.get()) {
                TransactionReceipt receipt = new TransactionReceipt();
                receipt.setTransactionHash(call.getArgument(0));
                receipt.setBlockNumber("0x1");
                receipt.setStatus(reverted ? "0x0" : "0x1");
                response.setResult(receipt);
            }
            when(request.send()).thenReturn(response);
            return request;
        });
    }

    // ===== J2：现场签到凭证与答谢前置校验 =====
    @Autowired org.example.timecoinweb.service.SignInCredentialService signCredentials;

    private void makeActivityOngoing() {
        jdbc.update("update activity set date=CURRENT_DATE, `begin`='00:00:00', `end`='23:59:59' where id=1");
    }

    @Test
    void signInRequiresRegistrationOwnershipAndValidCredential() {
        users.volAcceptActivity(1, 10);
        makeActivityOngoing();
        // 未报名者不能签到
        assertThrows(IllegalStateException.class, () -> users.volSignIn(1, 11, "any"));
        // 非活动所属老人不能签发
        assertThrows(IllegalStateException.class, () -> users.issueSignInCredential(1, 10, 3));
        String credential = users.issueSignInCredential(1, 10, 2);
        assertTrue(users.volSignIn(1, 10, credential));
        assertEquals(1, jdbc.queryForObject("select sign from activity_volunteer where activity_id=1 and volunteer_id=10", Integer.class));
        // 重复签到幂等
        assertTrue(users.volSignIn(1, 10, credential));
    }

    @Test
    void signInRejectsForgedAndCrossBoundCredentials() {
        users.volAcceptActivity(1, 10);
        makeActivityOngoing();
        String credential = users.issueSignInCredential(1, 10, 2);
        // 篡改签名
        String tampered = credential.substring(0, credential.length() - 2) + (credential.endsWith("A") ? "BB" : "AA");
        assertThrows(IllegalArgumentException.class, () -> users.volSignIn(1, 10, tampered));
        // 绑定到别的志愿者：凭证 volunteerId 不匹配
        users.volAcceptActivity(1, 11);
        assertThrows(IllegalArgumentException.class, () -> users.volSignIn(1, 11, credential));
        // 空凭证
        assertThrows(IllegalArgumentException.class, () -> users.volSignIn(1, 10, ""));
    }

    @Test
    void signInOutsideActivityWindowIsRejected() {
        users.volAcceptActivity(1, 10);
        // 活动在两天后，begin/end 为 09:00-10:00，不在时间窗内
        String credential = users.issueSignInCredential(1, 10, 2);
        assertThrows(IllegalStateException.class, () -> users.volSignIn(1, 10, credential));
    }

    @Test
    void rewardWithoutSignInIsRejected() {
        users.volAcceptActivity(1, 10);
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE),volunteer_reward=0");
        VolActivity change = volunteerChange();
        change.setStatus((short) 1);
        assertThrows(IllegalStateException.class, () -> users.updateVolActivity(change, 2));
    }

    // ===== J3：批量答谢人数/总额上限与余额预检 =====
    @Test
    void batchRewardEnforcesVolunteerCountCap() {
        users.volAcceptActivity(1, 10);
        users.volAcceptActivity(1, 11);
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE),volunteer_reward=10");
        jdbc.update("update `user` set coin_balance=1000 where id=2");
        int original = blockchain.getBatchRewardMaxVolunteers();
        try {
            blockchain.setBatchRewardMaxVolunteers(1);
            assertThrows(IllegalStateException.class, () -> users.batchCompleteVolunteers(2, 1));
        } finally {
            blockchain.setBatchRewardMaxVolunteers(original);
        }
    }

    @Test
    void batchWorkerUsesConfirmedRosterAndCountsAcceptedOrdersOnly() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE),volunteer_reward=10");
        jdbc.update("update `user` set coin_balance=20 where id=2");
        jdbc.update("insert into activity_volunteer(activity_id,volunteer_id,sign,status) values(1,10,1,0),(1,11,1,0)");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> batchService.submit(2,1,List.of(10),10));
        String job = batchService.submit(2,1,List.of(10,11),10);
        assertEquals(job, batchService.submit(2,1,List.of(10,11),10));
        assertEquals(0, jdbc.queryForObject("select count(*) from settlement_order", Integer.class));
        jdbc.update("update activity_volunteer set sign=0 where volunteer_id=11");
        jdbc.update("insert into activity_volunteer(activity_id,volunteer_id,sign,status) values(1,12,1,0)");
        batchService.dispatch();
        batchService.dispatch();
        var progress = batchService.progress(2,job);
        assertEquals("DONE", progress.get("state"));
        assertEquals(1, progress.get("done"));
        assertEquals(1, progress.get("failed"));
        assertEquals(List.of("10"), jdbc.queryForList("select to_user from settlement_order",String.class));
        assertEquals("PENDING", jdbc.queryForObject("select state from settlement_order",String.class));
    }

    @Autowired org.example.timecoinweb.service.BatchRewardService batchService;

    @Test
    void batchRewardEnforcesTotalCapAndBalancePrecheck() {
        users.volAcceptActivity(1, 10);
        users.volAcceptActivity(1, 11);
        jdbc.update("update activity set date=DATEADD('DAY',-1,CURRENT_DATE),volunteer_reward=100");
        BigInteger originalCap = blockchain.getBatchRewardTotalCap();
        try {
            // 总额上限：2 人 ×100 = 200 > 150
            blockchain.setBatchRewardTotalCap(BigInteger.valueOf(150));
            assertThrows(IllegalStateException.class, () -> users.batchCompleteVolunteers(2, 1));
            // 余额预检：总额 200 > 余额 50
            blockchain.setBatchRewardTotalCap(BigInteger.valueOf(100000));
            jdbc.update("update `user` set coin_balance=50 where id=2");
            assertThrows(IllegalStateException.class, () -> users.batchCompleteVolunteers(2, 1));
        } finally {
            blockchain.setBatchRewardTotalCap(originalCap);
        }
    }

    // ===== J4：用户冻结即时失效 =====
    @Autowired org.example.timecoinweb.mapper.UserMapper usersMapper;
    @Autowired org.example.timecoinweb.service.UserAuthCache authCache;

    @Test
    void frozenUserCannotUseTokenOrLoginUntilUnfrozen() throws Exception {
        // 冻结前可访问
        mvc.perform(get("/users/old").header("token", token(2, 1))).andExpect(status().isOk());
        usersMapper.setStatus(2, (short) 0);
        authCache.invalidate(2); // 直接改库后同步失效认证缓存（对应业务路径 ManageUserController.setStatus）
        // 冻结后 token 即时失效
        mvc.perform(get("/users/old").header("token", token(2, 1))).andExpect(status().isUnauthorized());
        // 冻结后不能登录
        org.example.pojo.User login = new org.example.pojo.User();
        login.setUsername("elder"); login.setPassword("test"); login.setRole((short) 1);
        org.example.timecoinweb.service.RegisterService reg = context.getBean(org.example.timecoinweb.service.RegisterService.class);
        assertNull(reg.login(login));
        // 解冻恢复
        usersMapper.setStatus(2, (short) 1);
        authCache.invalidate(2);
        mvc.perform(get("/users/old").header("token", token(2, 1))).andExpect(status().isOk());
    }

    // ===== J5：补偿追讨闭环 =====
    @Autowired org.example.timecoinweb.service.CompensationService compensationService;

    private void paidRewardForCompensation() {
        jdbc.update("insert into chain_tx_log(tx_type,from_account,to_account,amount,tx_hash,biz_type,biz_ref) "
                + "values('TRANSFER','2','10',10,'tx-paid','VOLUNTEER_REWARD','activity:1,vol:10')");
    }

    @Test
    void compensationCreateAndWriteOffIsIdempotent() {
        assertThrows(IllegalStateException.class, () -> compensationService.create(1, 10, 10, 2, 10));
        paidRewardForCompensation();
        assertThrows(IllegalArgumentException.class, () -> compensationService.create(1, 10, 11, 2, 10));
        var record = compensationService.create(1, 10, 10, 2, 10);
        assertEquals(record.getId(), compensationService.create(1, 10, null, 2, 10).getId());
        assertThrows(IllegalArgumentException.class, () -> compensationService.create(1, 10, 10, 2, 1));
        assertEquals(0, record.getStatus().intValue());
        // 平台核销 action=2
        assertEquals(2, compensationService.process(record.getId(), (short) 2));
        // 终态幂等：重复处理不报错、状态不变
        assertEquals(2, compensationService.process(record.getId(), (short) 2));
        assertEquals(2, compensationService.process(record.getId(), (short) 1));
        jdbc.update("delete from compensation_record where id=?", record.getId());
    }

    @Test
    void compensationRecoveryRequiresChainAndKeepsPendingOnFailure() {
        paidRewardForCompensation();
        var record = compensationService.create(1, 10, 10, 2, 10);
        blockchain.setEnabled(false);
        // 链未启用时追讨失败，记录保持待追讨
        assertThrows(IllegalStateException.class, () -> compensationService.process(record.getId(), (short) 1));
        assertEquals(0, jdbc.queryForObject("select status from compensation_record where id=?", Integer.class, record.getId()));
        String key = org.web3j.crypto.Hash.sha3String("business:COMPENSATION:compensation:" + record.getId());
        jdbc.update("insert into chain_submission(request_key,scope_key,payload_hash,tx_hash,raw_tx,state) "
                + "values(?,'scope','payload','tx-recovery','raw','SUBMITTED')", key);
        assertThrows(IllegalStateException.class, () -> compensationService.process(record.getId(), (short) 2));
        jdbc.update("delete from compensation_record where id=?", record.getId());
    }

    // ===== J9：密码强度策略 =====
    @Autowired org.example.timecoinweb.service.PasswordService passwordService;

    @Test
    void passwordStrengthRejectsWeakPasswords() {
        assertThrows(IllegalArgumentException.class, () -> passwordService.encode("short"));
        assertThrows(IllegalArgumentException.class, () -> passwordService.encode("allletters"));
        assertThrows(IllegalArgumentException.class, () -> passwordService.encode("12345678"));
        assertThrows(IllegalArgumentException.class, () -> passwordService.encode("password"));
        // 合规密码通过
        assertTrue(passwordService.matches("StrongPass123", passwordService.encode("StrongPass123")));
    }

    // ===== J10：DB 约束兜底 =====
    @Test
    void dbCheckConstraintsRejectInvalidData() {
        // 活动答谢金额为负应被 DB CHECK 拒绝
        assertThrows(Exception.class, () -> jdbc.update(
                "insert into activity(title,quota,deadline,date,`begin`,`end`,address,old_id,administrator_id,status,volunteer_reward) "
                        + "values('bad',1,DATEADD('DAY',1,CURRENT_TIMESTAMP),CURRENT_DATE,'09:00:00','10:00:00','x',1,1,2,-1)"));
        // 余额为负应被 DB CHECK 拒绝
        assertThrows(Exception.class, () -> jdbc.update("update `user` set coin_balance=-1 where id=2"));
        // 恢复余额，避免影响后续测试
        jdbc.update("update `user` set coin_balance=0 where id=2");
    }

    // ===== J11：对账维度扩展 =====
    @Autowired org.example.timecoinweb.service.CoinBalanceLedgerService ledgerService;
    @Autowired org.example.timecoinweb.service.IndexedLedgerAudit indexedAudit;
    @Autowired org.example.timecoinweb.mapper.ChainAccountMirrorMapper mirrors;

    @Test
    @org.springframework.transaction.annotation.Transactional
    void reconcileDoesNotOverwriteAnInterveningCredit() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        String platform = blockchain.getFeeRecipientUserId();
        jdbc.update("delete from chain_account_mirror where account_id=?", platform);
        doReturn(BigInteger.ZERO).when(chain).balanceOf(anyString());
        ledgerService.reconcileAll(false);
        assertNull(mirrors.selectById(platform));

        mirrors.credit(platform, 3);
        doAnswer(call -> {
            mirrors.credit(platform, 4);
            return BigInteger.TEN;
        }).when(chain).balanceOf(platform);
        doAnswer(call -> {
            userMapper.addCoinBalance(2, 5);
            return BigInteger.TEN;
        }).when(chain).balanceOf("2");
        var report = ledgerService.reconcileAll(true);
        assertEquals(0, report.get("fixedCount"));
        assertEquals(7L, mirrors.selectById(platform).getCoinBalance());
        assertEquals(5L, jdbc.queryForObject("select coin_balance from `user` where id=2", Long.class));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void reconcileIncludesSettlementAndSupplyDimensions() throws Exception {
        mockChain(new AtomicBoolean(true), false);
        doReturn(List.of(new org.web3j.abi.datatypes.generated.Uint256(100))).when(chain).callView(any());
        // 257笔已确认订单跨过一页，另有两笔分别缺交易哈希和确认凭据。
        jdbc.update("""
                insert into settlement_order(id,request_key,payload_hash,owner_id,biz_type,to_user,amount,state,tx_hash)
                select concat('o',x),concat('r',x),'payload',1,'MINT','1',1,'SUCCEEDED',
                       case when x=258 then null else concat('tx',x) end from system_range(1,259) as numbers(x)
                """);
        jdbc.update("""
                insert into chain_submission(request_key,scope_key,payload_hash,tx_hash,raw_tx,state)
                select concat('r',x),'scope','payload',concat('tx',x),'raw','CONFIRMED' from system_range(1,257) as numbers(x)
                """);
        String scope = blockchain.contractScope();
        jdbc.update("insert into chain_index_progress(scope_id,next_block) values(?,11)", scope);
        jdbc.update("""
                insert into chain_index_event(scope_id,block_number,log_index,tx_hash,event_type,to_user,amount)
                values (?,9,0,'tx1','MINT','1','1'), (?,9,1,'external','MINT','1','5'),
                       (?,10,0,'unlinked','MINT','1','1'), (?,10,1,'pending','MINT','1','2'),
                       (?,11,0,'outside','MINT','1','2')
                """, scope, scope, scope, scope, scope);
        jdbc.update("update settlement_order set biz_type='ADMIN_MINT' where id='o1'");
        jdbc.update("insert into chain_tx_log(tx_type,to_account,amount,tx_hash,biz_type) values "
                + "('MINT','1',1,'tx1','ADMIN_MINT'),('MINT','1',1,'unlinked','ADMIN_MINT')");
        jdbc.update("insert into chain_submission(request_key,scope_key,payload_hash,tx_hash,raw_tx,state) "
                + "values('waiting','scope','payload','pending','raw','SUBMITTED')");
        Map<String, Object> summary = ledgerService.reconcileAll(false);
        var indexed = (org.example.timecoinweb.service.IndexedLedgerAudit.Result)summary.get("indexedLedger");
        assertEquals(10L, indexed.indexedThroughBlock());
        assertEquals(1, indexed.awaitingLedger());
        assertEquals(List.of("external", "unlinked"), indexed.examples().stream()
                .map(org.example.timecoinweb.service.IndexedLedgerAudit.Issue::txHash).toList());
        var batch = indexedAudit.checkBatch(new org.example.timecoinweb.service.ChainEventIndexService.IndexedBatch(10, 10, 2));
        assertEquals(List.of("unlinked"), batch.examples().stream()
                .map(org.example.timecoinweb.service.IndexedLedgerAudit.Issue::txHash).toList());
        assertEquals(2, summary.get("settlementMismatchCount"));
        assertTrue(((List<?>) summary.get("settlementMismatches")).contains(
                Map.of("settlementId", "o259", "issue", "tx_hash无CONFIRMED凭据", "txHash", "tx259")));
        assertTrue(summary.containsKey("settlementMismatches"), "应包含结算单对账维度");
        assertTrue(summary.containsKey("supplyConservation"), "应包含铸币守恒断言");
        Object supply = summary.get("supplyConservation");
        assertTrue(supply instanceof Map);
        assertTrue(((Map<?, ?>) supply).containsKey("totalMinted"));
        assertEquals(BigInteger.valueOf(100), ((Map<?, ?>) supply).get("chainTotalSupply"));
        assertEquals(false, ((Map<?, ?>) supply).get("balanced"));
        assertEquals((int) summary.get("balanceMismatchCount") + (int) summary.get("settlementMismatchCount") + 1 + indexed.mismatchCount(),
                summary.get("mismatchCount"));
    }

    // ===== J8：余额读短 TTL 缓存 =====
    @Test
    void balanceReadCacheCachesUntilTtlAndCanBeInvalidated() {
        var cache = new org.example.timecoinweb.service.BalanceReadCache(3);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<BigInteger> loader = () -> {
            calls.incrementAndGet();
            return BigInteger.valueOf(100);
        };
        assertEquals(BigInteger.valueOf(100), cache.get("10", loader));
        assertEquals(BigInteger.valueOf(100), cache.get("10", loader));
        assertEquals(1, calls.get()); // 命中缓存，未再次 RPC
        cache.invalidate("10");
        assertEquals(BigInteger.valueOf(100), cache.get("10", loader));
        assertEquals(2, calls.get()); // 失效后重新加载
        // TTL=0 关闭缓存，每次直读
        var noCache = new org.example.timecoinweb.service.BalanceReadCache(0);
        noCache.get("11", loader); noCache.get("11", loader);
        assertEquals(4, calls.get());
    }

    // ===== J6：限流额度配置校验 =====
    @Test
    void rateLimiterRejectsNonPositiveHeavyGetLimit() {
        var interceptor = new org.example.timecoinweb.interceptor.RedisRateLimitInterceptor(null);
        org.springframework.test.util.ReflectionTestUtils.setField(interceptor, "writeLimit", 30);
        org.springframework.test.util.ReflectionTestUtils.setField(interceptor, "authLimit", 10);
        org.springframework.test.util.ReflectionTestUtils.setField(interceptor, "heavyGetEnabled", true);
        org.springframework.test.util.ReflectionTestUtils.setField(interceptor, "heavyGetLimit", 0);
        assertThrows(IllegalArgumentException.class, interceptor::validateLimits);
    }

    @SuppressWarnings("unchecked")
    private <T> org.springframework.beans.factory.ObjectProvider<T> provider(T value) {
        org.springframework.beans.factory.ObjectProvider<T> provider = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    private void concurrently(IntConsumer operation) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                int index = i;
                tasks.add(pool.submit(() -> {
                    start.await();
                    operation.accept(index);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> task : tasks) task.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
