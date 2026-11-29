package com.limelight.streamhub;

import org.junit.Test;
import static org.junit.Assert.*;

public class HubOverlayPlacementTest {
    @Test public void threeExpansionModesPreferSideOrActualLetterboxAndClampFloating(){
        var safe=new HubOverlayPlacement.Box(8,24,1264,752);
        var button=new HubOverlayPlacement.Box(16,80,48,48);
        var side=HubOverlayPlacement.sidePanel(button,440,620,safe,8);
        assertEquals(72,side.x);contained(side,safe);
        var portrait=new HubOverlayPlacement.Box(8,24,784,1152);
        var video=new HubOverlayPlacement.Box(0,280,800,500);
        var lower=HubOverlayPlacement.blackBars(440,620,portrait,video,280);
        assertEquals(556,lower.y);assertEquals(620,lower.height);assertEquals(784,lower.width);contained(lower,portrait);
        var upper=HubOverlayPlacement.blackBars(440,620,portrait,new HubOverlayPlacement.Box(0,650,800,500),280);
        assertEquals(24,upper.y);assertTrue(upper.y+upper.height<=650);contained(upper,portrait);
        var floating=HubOverlayPlacement.anchor(1400,1200,440,620,portrait);contained(floating,portrait);
        var noBars=HubOverlayPlacement.blackBars(440,620,safe,safe,280);contained(noBars,safe);
        assertEquals(safe.y+safe.height,noBars.y+noBars.height);
        var remoteNoBars=HubOverlayPlacement.blackBars(440,620,safe,safe,280,button);contained(remoteNoBars,safe);
        assertEquals(safe.x,remoteNoBars.x);
        assertEquals(button.y,remoteNoBars.y);
        var right = new HubOverlayPlacement.Box(1200,80,48,48);
        var fallbackRight = HubOverlayPlacement.blackBars(440,620,safe,safe,280,right);
        assertEquals(safe.x + safe.width, fallbackRight.x + fallbackRight.width);
    }
    private void contained(HubOverlayPlacement.Box child,HubOverlayPlacement.Box safe) {
        assertTrue(child.x>=safe.x && child.y>=safe.y);
        assertTrue(child.x+child.width<=safe.x+safe.width);
        assertTrue(child.y+child.height<=safe.y+safe.height);
    }
    @Test public void allEdgesRemainReachableAndMenusStayInWindow() {
        for(int[] size:new int[][]{{400,900},{1300,650},{360,240}}) {
            HubOverlayPlacement.Box safe=new HubOverlayPlacement.Box(24,32,size[0],size[1]);
            for(int x:new int[]{safe.x,safe.x+safe.width/2,safe.x+safe.width-88})
                for(int y:new int[]{safe.y,safe.y+safe.height/2,safe.y+safe.height-48}) {
                    HubOverlayPlacement.Box anchor=HubOverlayPlacement.anchor(x,y,88,48,safe);
                    assertEquals(x,anchor.x);assertEquals(y,anchor.y);
                    contained(anchor,safe);contained(HubOverlayPlacement.menu(anchor,420,620,safe,8,true),safe);
                }
        }
    }
    @Test public void rightEdgeOpensToLeftWithoutMovingTheButton() {
        HubOverlayPlacement.Box safe=new HubOverlayPlacement.Box(8,8,1200,900);
        HubOverlayPlacement.Box anchor=HubOverlayPlacement.anchor(1120,160,88,48,safe);
        HubOverlayPlacement.Box menu=HubOverlayPlacement.menu(anchor,420,620,safe,8,true);
        assertEquals(1120,anchor.x);assertTrue(menu.x+menu.width<=anchor.x-8);
    }
    @Test public void keyboardAndRotationClampAnchorByItsOwnSize() {
        HubOverlayPlacement.Box keyboard=new HubOverlayPlacement.Box(12,24,370,300);
        HubOverlayPlacement.Box anchor=HubOverlayPlacement.anchor(1200,900,88,48,keyboard);
        assertEquals(294,anchor.x);assertEquals(276,anchor.y);
        contained(HubOverlayPlacement.menu(anchor,420,620,keyboard,8,true),keyboard);
    }
}
